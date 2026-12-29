// Port of Sync Engine modules/Sync.ts and sync/{tasks,conflict-resolve}.
// MIT notice in assets/sync-engine-LICENSE.txt.
package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.sync.Operation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class Inventory(val files: Stats, val recreatedRoot: Boolean = false)

// Keys are relative paths. A directory has its own type instead of a trailing slash.
internal interface SyncFiles {
    suspend fun list(): Inventory
    suspend fun stat(key: String, directory: Boolean = false): SyncStat?
    suspend fun read(key: String, target: File, expected: SyncStat)
    suspend fun checksum(key: String, expected: SyncStat, temp: File): String = contentDigest(key, expected, temp)
    suspend fun prepareWrite(key: String, expected: SyncStat?, size: Long) = verify(key, expected)
    suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?): SyncStat
    suspend fun mkdir(key: String)
    suspend fun delete(key: String, expected: SyncStat)
    suspend fun move(old: String, key: String, expected: SyncStat): SyncStat
}

internal suspend fun SyncFiles.verify(key: String, expected: SyncStat?) {
    val now = stat(key, expected?.directory == true)
    check(if (expected == null) now == null else expected.sameVersion(now)) { "文件已变化，请重新预览" }
}

internal data class SyncPlan(val local: Stats, val remote: Stats, val tasks: List<SyncTask>) {
    val bulkRemoval get() = deletions >= 20 && deletions * 4 >= maxOf(local.size, remote.size)
    val deletions get() = tasks.count { it.removal }
    fun summary() = tasks.groupingBy { it.op }.eachCount().entries.joinToString(" · ") { "${it.key.label} ${it.value}" }
        .ifEmpty { "清单检查未发现待同步项" }
}

internal class SyncEngine(
    private val local: SyncFiles,
    private val remote: SyncFiles,
    private val records: MutableMap<String, SyncRecord>,
    private val tempDir: File,
    private val concurrency: Int = 8,
    private val phase: (String) -> Unit = {},
    private val comparing: (Int, Int) -> Unit = { _, _ -> },
    private val save: (Records) -> Unit,
) {
    var latestRemote: Stats? = null
        private set
    var cacheHit = false
        private set
    var singleEdit = false
        private set

    suspend fun plan(
        rules: SyncRules = SyncRules(), maxBytes: Long = 0, detectMoves: Boolean = true,
        cachedRemote: Stats? = null, automatic: Boolean = false,
        savedPaths: Set<String> = emptySet(), deep: Boolean = false,
        audit: Boolean = automatic && cachedRemote == null && !deep, editorUpload: Boolean = false,
        include: (String) -> Boolean = { true },
    ): SyncPlan = coroutineScope {
        latestRemote = null
        cacheHit = false
        singleEdit = false
        val started = monotonicMs()
        // During an editor session the scheduler always follows this with a full scan on exit.
        // Restrict the shortcut to a known pair. Missing files and unexpected versions never
        // turn into inferred deletes or new baselines here.
        val cache = cachedRemote.takeUnless { deep || audit }
        val direct = editorUpload && !deep && !audit && savedPaths.size <= 4
        if (automatic && savedPaths.isNotEmpty() && (cache != null || direct)) {
            val edits = linkedMapOf<String, SyncStat>()
            val right = linkedMapOf<String, SyncStat>()
            for (key in savedPaths) {
                if (!include(key)) break
                val pair = records[key] ?: break
                if (pair.directory || rules.strategy(key, false) !in setOf(Strategy.LOCAL, Strategy.BOTH)) break
                val left = local.stat(key) ?: break
                if (left.directory || left.uid == pair.local && pair.hash.isEmpty()) break
                val version = (if (cache != null) cache[key] else remote.stat(key)) ?: break
                if (version.directory || version.uid != pair.remote || !version.etag.strongTag()) break
                if (maxBytes > 0 && maxOf(left.size, version.size) > maxBytes) break
                right[key] = version
                edits[key] = if (left.uid == pair.local) left.copy(verified = local.checksum(key, left, tempDir)) else left
            }
            if (edits.size == savedPaths.size) {
                val tasks = SyncPlanner.plan(edits, right, edits.keys.associateWith { records.getValue(it) }, rules, maxBytes)
                if (tasks.isNotEmpty() && tasks.all { it.op == UPLOAD }) {
                    singleEdit = true
                    cacheHit = cache != null
                    phase("增量检查已保存文件 " + edits.size + if (cacheHit) " 项 · 命中远端清单缓存" else " 项 · 已查询远端版本")
                    return@coroutineScope SyncPlan(edits, right, tasks)
                }
            }
        }
        val localScan = async {
            local.list().files.filterTo(linkedMapOf()) { include(it.key) }.also { phase("本地扫描 ${it.size} 项 · ${monotonicMs() - started}ms") }
        }
        suspend fun scan(): Inventory {
            val start = monotonicMs()
            return remote.list().also { phase("远端扫描 ${it.files.size} 项 · ${monotonicMs() - start}ms") }
        }
        val remoteScan = if (cache == null) async { scan() } else null
        val l = localScan.await()
        // A saved file with unchanged metadata and no historical digest is untrusted.
        // Treat it as unpaired rather than allowing a concurrent remote edit/delete to win.
        var previous = records.filter { (key, pair) ->
            include(key) && !(key in savedPaths && !pair.directory && pair.hash.isEmpty() && l[key]?.uid == pair.local)
        }
        var usingCache = remoteScan == null
        var listing = remoteScan?.await() ?: Inventory(checkNotNull(cache))
        var r: MutableMap<String, SyncStat>
        var tasks: List<SyncTask>
        while (true) {
            ensureActive()
            if (listing.recreatedRoot) {
                records.clear()
                previous = emptyMap()
                save(records)
            }
            val compareStart = monotonicMs()
            r = listing.files.filterTo(linkedMapOf()) { include(it.key) }
            comparing(l.size, r.size)
            tasks = SyncPlanner.plan(l, r, previous, rules, maxBytes, false, automatic)
            phase("比较完成 ${tasks.size} 项 · ${monotonicMs() - compareStart}ms")
            if (!usingCache) break
            // Cached snapshots may only drive verified uploads. Never publish record changes,
            // downloads, moves, deletes or inferred directory changes from an old listing.
            if (tasks.all { it.op == UPLOAD && (it.key !in r ||
                    it.key in previous && r.getValue(it.key).etag.strongTag()) } &&
                savedPaths.all { key -> tasks.any { it.key == key } }) {
                cacheHit = true
                phase("命中远端清单缓存 ${r.size} 项")
                break
            }
            usingCache = false
            listing = scan()
        }
        val checked = if (usingCache) emptySet() else SyncVerification(local, remote, tempDir, concurrency, phase)
            .inspect(l, r, previous, tasks, rules, maxBytes, detectMoves, savedPaths, deep, audit)
        // Reuse the decision if the verified side is unchanged. Moves, conflicts
        // and new evidence can affect parent directories, so reconsider those together.
        val updates = mutableMapOf<String, SyncRecord>()
        var replan = false
        for (key in checked) {
            val pair = previous[key]
            val left = l[key]
            val right = r[key]
            if (pair == null || pair.hash.isEmpty() || left == null || right == null ||
                left.verified.isNotEmpty() && (left.uid != pair.local || pair.changed(left, true)) ||
                right.verified.isNotEmpty() && (right.uid != pair.remote || pair.changed(right, false))) {
                replan = true
            } else if (left.uid == pair.local && right.uid == pair.remote) {
                updates[key] = pair.copy(checkedAt = System.currentTimeMillis())
            }
        }
        if (replan) tasks = SyncPlanner.plan(l, r, previous, rules, maxBytes, detectMoves, automatic)
        val (hidden, visible) = tasks.partition { it.recordOnly }
        for (task in hidden) {
            if (task.op != ADD_RECORD) continue
            val left = l.getValue(task.key)
            val right = r.getValue(task.key)
            check(left.directory || left.verified.isNotEmpty() && left.verified == right.verified) { "文件内容未确认" }
            updates[task.key] = pairedRecord(left, right, left.verified)
        }
        hidden.filter { it.op == REMOVE_RECORD }.forEach { records.remove(it.key) }
        updates.forEach { (key, pair) -> records[key] = pair }
        if (hidden.isNotEmpty() || updates.isNotEmpty()) save(records)
        // Hidden pair updates must not invalidate an otherwise identical manual preview.
        if (checked.isNotEmpty()) {
            val active = visible.flatMapTo(hashSetOf()) { listOfNotNull(it.key, it.oldKey) }
            for (key in checked) if (key !in active) {
                l[key]?.let { l[key] = it.copy(verified = "") }
                r[key]?.let { r[key] = it.copy(verified = "") }
            }
        }
        if (visible.isEmpty()) latestRemote = r
        SyncPlan(l, r, visible.sortedWith(SyncPlanner.executionOrder))
    }

    // Publish only completed tasks, including on cancellation. Network calls never hold the vault lock.
    suspend fun execute(
        plan: SyncPlan, selected: Set<SyncTask> = plan.tasks.toSet(),
        policy: ConflictPolicy = ConflictPolicy.BOTH, choices: Map<String, ConflictPolicy> = emptyMap(),
        progress: (SyncTask, Int, Int) -> Unit = { _, _, _ -> },
    ): Int {
        val chosen = plan.tasks.filter { it in selected }
        // A rename that cannot be proved becomes a transfer plus a removal. Publish the
        // replacement first. Type changes still need their original dependency order.
        val replacements = chosen.filter { it.removal && it.key in (if (it.op == REMOVE_LOCAL) plan.remote else plan.local) }
        val (deferred, immediate) = chosen.partition { task ->
            task.removal && replacements.none { it.op == task.op &&
                (task.key == it.key || task.key.startsWith(it.key + "/")) }
        }
        val tasks = immediate + deferred.sortedByDescending { it.key.length }
        val l = ConcurrentHashMap(plan.local)
        val r = ConcurrentHashMap(plan.remote)
        val failed = mutableListOf<Exception>()
        val transferStart = monotonicMs()
        val transferred = java.util.concurrent.atomic.AtomicInteger()
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val received = java.util.concurrent.atomic.AtomicInteger()
        val movedDirs = mutableListOf<SyncTask>()
        var completed = 0
        suspend fun verifyWeakRemote(key: String, expected: SyncStat?) {
            if (expected != null && expected.verified.isNotEmpty() && !expected.etag.strongTag()) {
                require(remote.checksum(key, expected, tempDir) == expected.verified) { "文件内容已变化，请重新预览" }
            }
        }
        fun record(key: String, digest: String = "") = synchronized(records) {
            records[key] = pairedRecord(l.getValue(key), r.getValue(key), digest)
        }
        suspend fun perform(task: SyncTask) {
            val key = task.key
            val here = task.op.localTarget == true
            val target = if (here) local else remote
            val dest = if (here) l else r
            val other = if (here) remote else local
            val src = if (here) r else l
            val expected = dest[key]
            val original = src[key]
            when (task.op) {
                REMOVE_LOCAL, REMOVE_REMOTE -> {
                    other.verify(key, original)
                    target.verify(key, expected)
                    if (!here) verifyWeakRemote(key, expected)
                    target.delete(key, checkNotNull(expected))
                    dest.remove(key)
                    records.remove(key)
                }
                CREATE_LOCAL, CREATE_REMOTE -> {
                    other.verify(key, original)
                    target.verify(key, null)
                    target.mkdir(key)
                    dest[key] = SyncStat(directory = true)
                    record(key)
                }
                UPLOAD, DOWNLOAD -> {
                    check(expected?.directory != true) { "目标目录尚未移除" }
                    staged { file ->
                        other.read(key, file, checkNotNull(original))
                        require(file.length() == original.size) { "读取不完整" }
                        val digest = file.digest()
                        require(original.verified.isEmpty() || original.verified == digest) { "文件内容已变化，请重新预览" }
                        if (!here) verifyWeakRemote(key, expected)
                        target.prepareWrite(key, expected, file.length())
                        dest[key] = target.write(key, file, original.modifiedMs, expected)
                        record(key, digest)
                    }
                }
                MOVE_LOCAL, MOVE_REMOTE -> {
                    val old = checkNotNull(task.oldKey)
                    val before = dest.getValue(old)
                    other.verify(old, src[old])
                    other.verify(key, original)
                    target.verify(old, before)
                    target.verify(key, null)
                    if (task.directory) {
                        // Never recursively move excluded children. Child moves remain in the plan.
                        target.mkdir(key)
                        dest[key] = SyncStat(directory = true)
                        movedDirs += task
                    } else {
                        val digest = checkNotNull(original).verified
                        check(digest.isNotEmpty() && digest == before.verified) { "无法确认移动文件内容" }
                        if (here) check(target.checksum(old, before, tempDir) == digest) { "本地文件已变化" }
                        else check(other.checksum(key, original, tempDir) == digest) { "本地文件已变化" }
                        if (here) verifyWeakRemote(key, original) else verifyWeakRemote(old, before)
                        dest[key] = target.move(old, key, before)
                        dest.remove(old)
                        records.remove(old)
                        record(key, digest)
                    }
                }
                CONFLICT -> {
                    val choice = choices[key] ?: policy
                    val left = l.getValue(key)
                    val right = r.getValue(key)
                    val push = when (choice) {
                        ConflictPolicy.LOCAL -> true
                        ConflictPolicy.REMOTE -> false
                        else -> left.modifiedMs > right.modifiedMs
                    }
                    if (choice != ConflictPolicy.BOTH) {
                        perform(SyncTask(key, if (push) UPLOAD else DOWNLOAD))
                        return
                    }
                    staged { a -> staged inner@{ b ->
                        local.read(key, a, left)
                        remote.read(key, b, right)
                        require(a.length() == left.size && b.length() == right.size) { "冲突文件读取不完整" }
                        val localHash = a.digest()
                        val remoteHash = b.digest()
                        require((left.verified.isEmpty() || left.verified == localHash) &&
                            (right.verified.isEmpty() || right.verified == remoteHash)) { "冲突文件已变化，请重新预览" }
                        if (localHash == remoteHash) {
                            record(key, localHash)
                            return@inner
                        }
                        check(!key.isRecordFile()) { "历史或备注有冲突，请指定保留哪一端" }
                        var copy = conflictKey(key)
                        while (l.containsKey(copy) || r.containsKey(copy) || copy in records) copy = conflictKey(copy)
                        local.verify(copy, null)
                        remote.verify(copy, null)
                        // Preserve the older version on both sides before publishing the canonical one.
                        val older = if (push) b else a
                        val time = if (push) right.modifiedMs else left.modifiedMs
                        if (key.endsWith(".md", true)) separateConflictId(older, if (push) a else b)
                        l[copy] = local.write(copy, older, time, null)
                        r[copy] = remote.write(copy, older, time, null)
                        record(copy, older.digest())
                        local.verify(key, left)
                        remote.verify(key, right)
                        if (push) verifyWeakRemote(key, right)
                        if (push) r[key] = remote.write(key, a, left.modifiedMs, right)
                        else l[key] = local.write(key, b, right.modifiedMs, left)
                        record(key, if (push) localHash else remoteHash)
                    } }
                }
                else -> error("记录任务不应进入传输队列")
            }
        }

        suspend fun attempt(block: suspend () -> Unit) {
            currentCoroutineContext().ensureActive()
            try {
                block()
                synchronized(failed) { completed++ }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (pending: SavePending) {
                throw pending
            } catch (error: Exception) {
                synchronized(failed) { failed += error }
            }
        }
        suspend fun finishMoves() {
            for (task in movedDirs.asReversed()) attempt {
                val here = task.op == MOVE_LOCAL
                val target = if (here) local else remote
                val dest = if (here) l else r
                val old = checkNotNull(task.oldKey)
                check(dest.keys.none { it.startsWith("$old/") }) { "移动尚未完成，已保留原目录" }
                target.delete(old, dest.getValue(old))
                dest.remove(old)
                records.remove(old)
                record(task.key)
            }
            movedDirs.clear()
        }
        try {
            var index = 0
            fun smallTransfer(task: SyncTask) = when (task.op) {
                UPLOAD -> (l[task.key]?.size ?: Long.MAX_VALUE) < PART_SIZE
                DOWNLOAD -> (r[task.key]?.size ?: Long.MAX_VALUE) < PART_SIZE
                else -> false
            }
            // Structural operations and conflicts keep the planner order. Never mix them with
            // workers touching their children. Large transfers use the same budget for parts.
            suspend fun dispatch(task: SyncTask) {
                progress(task, transferred.incrementAndGet(), tasks.size)
                val start = monotonicMs()
                attempt {
                    perform(task)
                    if (task.op == UPLOAD) sent.incrementAndGet()
                    if (task.op == DOWNLOAD) received.incrementAndGet()
                    phase("${task.op.label}完成 · ${monotonicMs() - start}ms")
                }
            }
            while (index < tasks.size) {
                if (index == immediate.size && failed.isNotEmpty()) break
                val task = tasks[index]
                if (task.region > 2 && movedDirs.isNotEmpty()) finishMoves()
                if (smallTransfer(task)) {
                    val first = index
                    while (index < tasks.size && smallTransfer(tasks[index])) index++
                    parallelFor(index - first, concurrency) { dispatch(tasks[first + it]) }
                } else {
                    index++
                    dispatch(task)
                    if (task in movedDirs) completed--
                }
            }
            finishMoves()
        } finally {
            phase("传输结束 · 上传 $sent · 下载 $received · ${monotonicMs() - transferStart}ms")
            save(records)
        }
        latestRemote = if (failed.isEmpty()) r.mapValues { (_, stat) ->
            if (stat.verified.isEmpty()) stat else stat.copy(verified = "")
        } else null
        if (failed.isNotEmpty()) throw SyncFailures(completed, failed.size, failed.first())
        return completed
    }

    private suspend fun staged(block: suspend (File) -> Unit) {
        // The first outputStream creates the snapshot. Avoid a second open/close per transfer.
        val file = File(tempDir, "sync-${java.util.UUID.randomUUID()}.part")
        try { block(file) } finally { file.delete() }
    }

    private fun conflictKey(key: String): String {
        val dot = key.lastIndexOf('.')
        return if (dot <= key.lastIndexOf('/')) "$key.conflict" else key.take(dot) + ".conflict" + key.substring(dot)
    }
}

internal fun String.isRecordFile() = startsWith(".KardLeaf/history/") || startsWith(".KardLeaf/remarks/")

internal class SyncFailures(val completed: Int, val failed: Int, cause: Exception) : IOException("同步未完成", cause)

internal fun File.digest(): String = inputStream().use { input ->
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
    }
    digest.digest().s3Hex()
}

// A second Markdown file with the same KardLeaf ID would share history and remarks with the original.
// Only touch the app-generated ID in the staged conflict copy. Leave the canonical file and body intact.
internal fun separateConflictId(copy: File, original: File) {
    fun id(file: File): MatchGroup? {
        val header = file.inputStream().use { input ->
            val bytes = ByteArray(minOf(16384L, file.length()).toInt())
            java.io.DataInputStream(input).readFully(bytes)
            String(bytes, Charsets.ISO_8859_1)
        }
        if (!header.startsWith("---\n") && !header.startsWith("---\r\n")) return null
        val end = Regex("""(?m)^---\r?$""").find(header, 3)?.range?.first ?: return null
        return Regex("""(?m)^kardleaf_id:[ \t]*(kl_[a-f0-9]+_[a-f0-9]{8})[ \t]*\r?$""")
            .find(header.substring(0, end))?.groups?.get(1)
    }
    val found = id(copy) ?: return
    if (found.value != id(original)?.value) return
    java.io.RandomAccessFile(copy, "rw").use {
        it.seek(found.range.last - 7L)
        it.writeBytes(java.util.UUID.randomUUID().toString().take(8))
    }
}
