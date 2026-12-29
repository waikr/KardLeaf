package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.sync.Operation.*
import java.io.File

/** Read the actual bytes, never interpret provider ETags as content digests. */
internal suspend fun SyncFiles.contentDigest(key: String, expected: SyncStat, tempDir: File): String {
    val file = File.createTempFile("check-", ".part", tempDir)
    try {
        read(key, file, expected)
        require(file.length() == expected.size) { "校验时读取不完整" }
        return file.digest()
    } finally { file.delete() }
}

internal fun pairedRecord(left: SyncStat, right: SyncStat, digest: String): SyncRecord {
    if (left.directory) return SyncRecord(left, right)
    require(digest.isNotEmpty() && left.size == right.size) { "文件尚未校验" }
    return SyncRecord(left.uid, right.uid, false, digest, System.currentTimeMillis())
}

// Only annotate plan-owned listings, after all reads succeed.
internal class SyncVerification(
    private val local: SyncFiles, private val remote: SyncFiles, private val temp: File,
    private val concurrency: Int, private val phase: (String) -> Unit,
) {
    suspend fun inspect(
        left: MutableMap<String, SyncStat>, right: MutableMap<String, SyncStat>, records: Records, candidates: List<SyncTask>,
        rules: SyncRules, limit: Long, moves: Boolean, saved: Set<String>, deep: Boolean, audit: Boolean,
    ): Set<String> {
        val checks = linkedMapOf<String, Int>()
        fun add(key: String, sides: Int) {
            checks[key] = (checks[key] ?: 0) or sides
        }
        val creates = mutableMapOf<Pair<Boolean, Long>, MutableList<String>>()
        val removes = mutableMapOf<Pair<Boolean, Long>, MutableList<String>>()
        for (task in candidates) {
            if (task.directory) continue
            val key = task.key
            val l = left[key]
            val r = right[key]
            val record = records[key]
            val known = record?.hash?.isNotEmpty() == true
            if (l != null && r != null && !l.directory && !r.directory && l.size == r.size &&
                (record == null || task.op == CONFLICT)) {
                add(key, BOTH)
                continue
            }
            val here = task.op.localTarget ?: continue
            val target = if (here) l else r
            val source = if (here) r else l
            // Before replacing or deleting a file, recheck the side at risk.
            if (known && target != null && !target.directory && (here || !target.etag.strongTag()))
                add(key, if (here) LOCAL else REMOTE)
            if (moves && (target == null || source == null)) {
                val sizes = if (task.removal) removes else creates
                val size = checkNotNull(target ?: source).size
                sizes.getOrPut(here to size) { mutableListOf() }.add(key)
            }
        }
        for ((group, old) in removes) {
            val new = creates[group] ?: continue
            old.forEach { add(it, if (group.first) LOCAL else REMOTE) }
            new.forEach { add(it, if (group.first) REMOTE else LOCAL) }
        }

        // Sample unchanged pairs independently of conflicts waiting for user review.
        if (deep || audit || saved.isNotEmpty()) {
            fun eligible(key: String): Boolean {
                val l = left[key] ?: return false
                val r = right[key] ?: return false
                return !l.directory && !r.directory && (limit == 0L || maxOf(l.size, r.size) <= limit) &&
                    rules.strategy(key, false) != Strategy.NONE
            }
            val oldest = mutableListOf<String>()
            if (audit && !deep) for ((key, record) in records) {
                if (oldest.size == 4 && record.checkedAt >= records.getValue(oldest.last()).checkedAt) continue
                if (key in saved || key in checks || !eligible(key)) continue
                val l = left.getValue(key)
                val r = right.getValue(key)
                if (maxOf(l.size, r.size) > 1024 * 1024 || l.uid != record.local || r.uid != record.remote) continue
                if (oldest.size == 4) oldest.removeAt(3)
                oldest.add(key)
                oldest.sortBy { records.getValue(it).checkedAt }
            }
            for (key in if (deep) left.keys else oldest + saved) {
                if (!eligible(key)) continue
                val b = records[key]
                val l = left.getValue(key)
                val r = right.getValue(key)
                if (deep || b != null && l.uid == b.local && r.uid == b.remote) {
                    add(key, if (deep || b?.hash.isNullOrEmpty() || !r.etag.strongTag()) BOTH else LOCAL)
                }
            }
        }
        if (checks.isEmpty()) return emptySet()
        check(temp.isDirectory || temp.mkdirs()) { "无法创建同步临时目录" }
        phase("正在校验文件内容 · 共 " + checks.size + " 项")
        val jobs = checks.entries.toList()
        val results = arrayOfNulls<Pair<SyncStat?, SyncStat?>>(jobs.size)
        parallelFor(jobs.size, concurrency.coerceAtMost(4)) { i ->
            val (key, sides) = jobs[i]
            val l = left[key]
            val r = right[key]
            suspend fun SyncStat.verify(files: SyncFiles) = copy(verified = files.checksum(key, this, temp))
            var b = if (sides and REMOTE == 0) null else checkNotNull(r).verify(remote)
            var a = if (sides and LOCAL == 0) null else checkNotNull(l).verify(local)
            // A target check can turn a transfer into a two-sided edit. Compare both
            // contents just as for a conflict detected from the initial listing.
            val pair = records[key]
            if (sides != BOTH && pair != null && l != null && r != null && !l.directory && !r.directory &&
                l.size == r.size && pair.changed(a ?: l, true) && pair.changed(b ?: r, false)) {
                if (a == null) a = l.verify(local)
                if (b == null) b = r.verify(remote)
            }
            results[i] = a to b
        }
        jobs.forEachIndexed { i, (key, _) ->
            val (a, b) = checkNotNull(results[i])
            if (a != null) left[key] = a
            if (b != null) right[key] = b
        }
        return checks.keys
    }

    private companion object {
        const val LOCAL = 1
        const val REMOTE = 2
        const val BOTH = LOCAL or REMOTE
    }
}
