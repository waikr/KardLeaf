// Kotlin port of Sync Engine's sync/decision, utils/is-changed and utils/detect-moves.
// MIT notice in assets/sync-engine-LICENSE.txt.
package com.kangle.kardleaf.data.sync

import com.google.gson.annotations.SerializedName
import com.kangle.kardleaf.data.sync.Operation.*

internal data class SyncStat(
    val size: Long = 0,
    val modifiedMs: Long = 0,
    val hash: String = "",
    val etag: String = "",
    val directory: Boolean = false,
    // Content sampled for this plan only. Never use it as a provider's version ID.
    val verified: String = "",
) {
    // ETags identify versions on one endpoint. They are never compared with content hashes.
    val uid: String get() = when {
        directory -> ""
        etag.isNotBlank() -> etag.trim().removePrefix("W/").trim('"')
        modifiedMs <= 0 && hash.isNotBlank() -> hash
        else -> "$modifiedMs~$size"
    }
    fun sameVersion(other: SyncStat?): Boolean = other != null && directory == other.directory &&
        (directory || size == other.size && uid == other.uid)
}

internal data class SyncRecord(
    @field:SerializedName("local") val local: String,
    @field:SerializedName("remote") val remote: String,
    @field:SerializedName("isDir") val directory: Boolean = false,
    @field:SerializedName("digest") val hash: String = "",
    @field:SerializedName("checked") val checkedAt: Long = 0,
) {
    constructor(local: SyncStat, remote: SyncStat) : this(local.uid, remote.uid, local.directory)

    fun changed(stat: SyncStat?, here: Boolean): Boolean {
        if (stat == null || directory != stat.directory) return true
        if (hash.isNotEmpty() && stat.verified.isNotEmpty()) return hash != stat.verified
        return stat.uid != if (here) local else remote
    }
}

internal enum class Strategy(val label: String) {
    BOTH("双向同步"), LOCAL("以本地为准"), REMOTE("以远端为准"), NONE("排除"),
}
internal enum class ConflictPolicy(val label: String) {
    BOTH("保留两份"), LATEST("保留较新"), LOCAL("保留本地"), REMOTE("保留远端"),
}
internal enum class Operation(val label: String, val localTarget: Boolean? = null) {
    UPLOAD("上传", false), DOWNLOAD("下载", true), CONFLICT("冲突"),
    CREATE_LOCAL("新建本地目录", true), CREATE_REMOTE("新建远端目录", false),
    REMOVE_LOCAL("删除本地", true), REMOVE_REMOTE("删除远端", false),
    MOVE_LOCAL("移动本地", true), MOVE_REMOTE("移动远端", false),
    ADD_RECORD("建立记录"), REMOVE_RECORD("清理记录"),
}

internal data class SyncTask(val key: String, val op: Operation, val directory: Boolean = false, val oldKey: String? = null) {
    val removal get() = op == REMOVE_LOCAL || op == REMOVE_REMOTE
    val recordOnly get() = op == ADD_RECORD || op == REMOVE_RECORD
    val region get() = when {
        removal -> if (directory) 3 else 0
        // A directory move creates its destination first. Order it with all other
        // directory creations so every parent exists before its children.
        directory && (oldKey != null || op == CREATE_LOCAL || op == CREATE_REMOTE) -> 1
        oldKey != null -> 2
        else -> 4
    }
}

internal typealias Stats = Map<String, SyncStat>
internal typealias Records = Map<String, SyncRecord>

internal object SyncPlanner {
    val executionOrder = compareBy<SyncTask> { it.region }.thenBy {
        val length = it.key.length + if (it.directory) 1 else 0
        when (it.region) { 1, 2 -> length; 3 -> -length; else -> 0 }
    }

    fun plan(
        local: Stats, remote: Stats, records: Records,
        rules: SyncRules = SyncRules(), maxBytes: Long = 0, detectMoves: Boolean = true, automatic: Boolean = false,
    ): List<SyncTask> {
        val keys = linkedSetOf<String>().apply { addAll(local.keys); addAll(remote.keys); addAll(records.keys) }
        val groups = linkedMapOf<Strategy, MutableList<String>>()
        val ancestors = hashSetOf<String>()
        for (key in keys) {
            val l = local[key]
            val r = remote[key]
            if (maxBytes > 0 && ((l?.size ?: 0) > maxBytes || (r?.size ?: 0) > maxBytes)) continue
            val strategy = rules.strategy(key, l?.directory ?: r?.directory ?: records.getValue(key).directory)
            groups.getOrPut(strategy) { mutableListOf() }.add(key)
            if (strategy != Strategy.NONE && (l != null || r != null)) {
                var parent = key.substringBeforeLast('/', "")
                while (parent.isNotEmpty() && ancestors.add(parent)) parent = parent.substringBeforeLast('/', "")
            }
        }
        val tasks = mutableListOf<SyncTask>()
        for ((strategy, paths) in groups) {
            if (strategy == Strategy.NONE) {
                // Excluded probe folders only carry included descendants. Never delete them.
                for (key in paths) if (key in ancestors) {
                    if (remote[key] == null && local[key]?.directory == true) tasks += SyncTask(key, CREATE_REMOTE, true)
                    if (local[key] == null && remote[key]?.directory == true) tasks += SyncTask(key, CREATE_LOCAL, true)
                }
                continue
            }
            val bucket = if (paths.size == keys.size) null else paths.toHashSet()
            val l = if (bucket == null) local else local.filterKeys { it in bucket }
            val r = if (bucket == null) remote else remote.filterKeys { it in bucket }
            val b = if (bucket == null) records else records.filterKeys { it in bucket }
            tasks += if (strategy == Strategy.BOTH) bidirectional(l, r, b, automatic) else mirror(l, r, b, strategy == Strategy.LOCAL)
        }
        return if (detectMoves && tasks.any { it.removal }) convertMoves(tasks, local, remote, records) else tasks
    }

    private fun bidirectional(local: Stats, remote: Stats, records: Records, automatic: Boolean): List<SyncTask> {
        val tasks = mutableListOf<SyncTask>()
        val folders = mutableListOf<String>()
        val mismatches = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (key in local.keys + remote.keys + records.keys) {
            val l = local[key]
            val r = remote[key]
            val b = records[key]
            when {
                l == null && r == null -> missing += key
                l != null && r != null && l.directory != r.directory -> mismatches += key
                l?.directory == true || r?.directory == true -> folders += key
                else -> {
                    val lc = b == null || b.changed(l, true)
                    val rc = b == null || b.changed(r, false)
                    val op = when {
                        l == null -> if (rc) DOWNLOAD else REMOVE_REMOTE
                        r == null -> if (lc) UPLOAD else REMOVE_LOCAL
                        l.verified.isNotEmpty() && l.verified == r.verified -> ADD_RECORD
                        b == null -> CONFLICT
                        !lc && !rc && l.verified.isNotEmpty() && r.verified.isNotEmpty() -> CONFLICT
                        lc && rc -> CONFLICT
                        lc -> UPLOAD
                        rc -> DOWNLOAD
                        else -> continue
                    }
                    tasks += SyncTask(key, op)
                }
            }
        }

        fun newFolders(stats: Stats) = stats.filter { (k, v) -> v.directory && k !in records }.keys
        val newLocal = newFolders(local)
        val newRemote = newFolders(remote)
        val transfers = tasks.filter { it.op == CONFLICT || it.op == DOWNLOAD || it.op == UPLOAD }
        fun changed(key: String, localSide: Boolean, checkTransfers: Boolean): Boolean {
            val b = records[key] ?: return true
            val current = (if (localSide) local else remote)[key] ?: return true
            if (current.directory != b.directory) return true
            if (!current.directory) return b.changed(current, localSide)
            return (checkTransfers && transfers.any { it.key.startsWith("$key/") }) ||
                (if (localSide) newLocal else newRemote).any { it.startsWith("$key/") }
        }
        for (key in folders) {
            val op = when {
                key !in local -> if (changed(key, false, true)) CREATE_LOCAL else REMOVE_REMOTE
                key !in remote -> if (changed(key, true, true)) CREATE_REMOTE else REMOVE_LOCAL
                key !in records -> ADD_RECORD
                else -> continue
            }
            tasks += SyncTask(key, op, true)
        }
        for (key in mismatches) {
            val push = changed(key, true, false)
            if (push && changed(key, false, false)) {
                check(automatic) { "同一路径的文件和目录冲突，请先改名" }
                tasks += SyncTask(key, CONFLICT, directory = true)
                continue
            }
            replace(tasks, key, push, local.getValue(key), remote.getValue(key))
        }
        missing.forEach { tasks += SyncTask(it, REMOVE_RECORD) }
        return tasks
    }

    private fun mirror(local: Stats, remote: Stats, records: Records, push: Boolean): List<SyncTask> {
        val source = if (push) local else remote
        val target = if (push) remote else local
        val tasks = mutableListOf<SyncTask>()
        for (key in source.keys + target.keys + records.keys) {
            val from = source[key]
            val to = target[key]
            val b = records[key]
            when {
                from == null && to == null -> tasks += SyncTask(key, REMOVE_RECORD)
                from == null -> tasks += SyncTask(key, if (push) REMOVE_REMOTE else REMOVE_LOCAL, to!!.directory)
                to == null -> tasks += create(key, push, from.directory)
                from.directory != to.directory -> replace(tasks, key, push, local.getValue(key), remote.getValue(key))
                from.verified.isNotEmpty() && to.verified.isNotEmpty() ->
                    tasks += if (from.verified == to.verified) SyncTask(key, ADD_RECORD) else create(key, push, false)
                b == null && from.directory -> tasks += SyncTask(key, ADD_RECORD, true)
                !from.directory && (b == null || b.changed(local[key], true) || b.changed(remote[key], false)) ->
                    tasks += create(key, push, false)
            }
        }
        return tasks
    }

    private fun create(key: String, push: Boolean, dir: Boolean) = SyncTask(key,
        if (dir) { if (push) CREATE_REMOTE else CREATE_LOCAL } else if (push) UPLOAD else DOWNLOAD, dir)

    private fun replace(tasks: MutableList<SyncTask>, key: String, push: Boolean, local: SyncStat, remote: SyncStat) {
        tasks += SyncTask(key, if (push) REMOVE_REMOTE else REMOVE_LOCAL, if (push) remote.directory else local.directory)
        tasks += create(key, push, if (push) local.directory else remote.directory)
    }

    private fun convertMoves(tasks: List<SyncTask>, local: Stats, remote: Stats, records: Records): List<SyncTask> {
        val paired = hashSetOf<SyncTask>()
        val moves = mutableListOf<SyncTask>()
        // A move needs one unique source and destination with the same verified bytes.
        val creates = tasks.filter { (it.op == DOWNLOAD && it.key !in local) || (it.op == UPLOAD && it.key !in remote) }
            .groupBy { it.op.localTarget to (if (it.op == DOWNLOAD) remote else local).getValue(it.key).verified }
        val deletes = tasks.filter { it.removal && !it.directory && records[it.key]?.directory == false &&
            it.key !in (if (it.op == REMOVE_LOCAL) remote else local) }
            .groupBy { it.op.localTarget to (if (it.op == REMOVE_LOCAL) local else remote).getValue(it.key).verified }
        for ((pair, candidates) in deletes) {
            if (pair.second.isEmpty()) continue
            val deleted = candidates.singleOrNull() ?: continue
            val created = creates[pair]?.singleOrNull() ?: continue
            val here = deleted.op == REMOVE_LOCAL
            paired += deleted
            paired += created
            moves += SyncTask(created.key, if (here) MOVE_LOCAL else MOVE_REMOTE, false, deleted.key)
        }
        val result = tasks.filterNot { it in paired }.toMutableList()
        result += moves
        fun String.parent() = substringBeforeLast('/', "")
        while (true) {
            var collapsed = false
            for (deleted in result.filter { it.removal && it.directory }.sortedByDescending { it.key.length }) {
                val here = deleted.op == REMOVE_LOCAL
                val children = result.filter { it.op.localTarget == here && (it.oldKey ?: it.key).parent() == deleted.key }
                val dest = children.firstOrNull()?.key?.parent() ?: continue
                if (children.any { it.oldKey == null || it.key.parent() != dest ||
                        it.oldKey.substringAfterLast('/') != it.key.substringAfterLast('/') }) continue
                val created = result.find { it.key == dest && it.op == if (here) CREATE_LOCAL else CREATE_REMOTE } ?: continue
                result.remove(deleted)
                result.remove(created)
                result += SyncTask(dest, if (here) MOVE_LOCAL else MOVE_REMOTE, true, deleted.key)
                collapsed = true
                break
            }
            if (!collapsed) return result
        }
    }
}
