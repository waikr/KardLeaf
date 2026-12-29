package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.prefs.SyncOptions

internal enum class Trigger(val label: String) {
    EDIT("实时同步"), RECEIVE("检查远端"), TIMER("定时同步"), FOCUS("返回前台"), START("启动同步"), RESCAN("重新检查"),
}

// One queue per active pair. Triggers stay pending until the run finishes, including across
// a pause/cancellation. A full scan always takes priority over an edit with a cached listing.
internal class SyncSchedule(private var startupDone: Boolean = false) {
    private val pending = mutableSetOf<Trigger>()
    private var started: Long? = null
    private var lastFull: Long? = null
    private var handled = 0L
    private var retryAt = 0L
    private var limitedUntil = 0L
    private var failures = 0
    private var deferred = false
    private var focus = false
    private var intervalAt = 0L
    private var receiveAt = 0L
    private var receiveDelay = 5_000L

    fun resume(now: Long) {
        focus = started != null
        if (started == null) started = now
        receiveAt = if (focus) now else now + 5_000L
    }

    fun due(now: Long, options: SyncOptions, dirty: Long, editing: Boolean): Trigger? {
        val first = started ?: return null
        if (options.startup && !startupDone && now - first >= options.startupSec * 1000L) pending += Trigger.START
        if (focus && options.focus && (lastFull == null || now - lastFull!! >= options.focusSec * 1000L)) pending += Trigger.FOCUS
        focus = false
        if (options.scheduled && now - intervalAt.coerceAtLeast(first) >= options.interval * 1000L) pending += Trigger.TIMER
        if (options.realtime && dirty > handled && now - dirty >= options.debounceSec * 1000L) pending += Trigger.EDIT
        // Explicit timers retain the user's cadence. Never poll over an active save.
        if (options.realtime && options.receiveChanges && !options.scheduled && !editing &&
            dirty <= handled && now >= receiveAt) pending += Trigger.RECEIVE
        if (deferred && !editing) pending += Trigger.RESCAN
        if (now < retryAt) return null
        if (editing && deferred && Trigger.EDIT !in pending) return null
        return pending.maxByOrNull { it.ordinal }
    }

    fun success(now: Long, dirty: Long, editing: Boolean, cached: Boolean, changed: Boolean = false) {
        receiveDelay = when {
            changed || dirty > handled -> 5_000L
            Trigger.RECEIVE in pending -> (receiveDelay * 2).coerceAtMost(300_000L)
            else -> receiveDelay
        }
        receiveAt = now + receiveDelay
        if (Trigger.START in pending) startupDone = true
        if (!editing && !cached) lastFull = now
        if (!cached) intervalAt = now
        handled = dirty
        deferred = editing
        pending.clear()
        failures = 0
        retryAt = 0
    }

    fun canJoin(now: Long) = now >= retryAt

    fun reconnected(now: Long, options: SyncOptions) {
        // A network transition may release local backoff, never a server Retry-After.
        if (Trigger.RESCAN in pending) retryAt = maxOf(now, limitedUntil)
        if (options.realtime && options.receiveChanges && !options.scheduled) receiveAt = now
    }

    fun failure(now: Long, savePending: Boolean, serverRetryAt: Long = 0) {
        limitedUntil = serverRetryAt
        pending += Trigger.RESCAN
        if (!savePending) failures = (failures + 1).coerceAtMost(8)
        retryAt = maxOf(serverRetryAt, now + if (savePending) 1000L else (1000L shl failures).coerceAtMost(300_000L))
    }
}

internal fun SyncPlan.automaticTasks(editing: Boolean): Set<SyncTask> {
    // Don't populate a suddenly empty side and thereby authorize its deletions on the next run.
    if ((local.isEmpty() || remote.isEmpty()) && tasks.any { it.removal }) return emptySet()
    if (bulkRemoval) return emptySet()
    val blocked = hashSetOf<String>()
    val ancestors = hashSetOf<String>()
    fun block(key: String) {
        blocked.add(key)
        var parent = key.substringBeforeLast('/', "")
        while (parent.isNotEmpty() && ancestors.add(parent)) parent = parent.substringBeforeLast('/', "")
    }
    fun unsafe(key: String): Boolean {
        var path = key
        while (path.isNotEmpty()) {
            if (path in blocked) return true
            path = path.substringBeforeLast('/', "")
        }
        return false
    }
    for (task in tasks) {
        // A deletion with a source at the same path is a file/directory replacement.
        val source = if (task.op == Operation.REMOVE_LOCAL) remote else local
        if (task.removal && task.key in source ||
            task.op == Operation.CONFLICT || editing && task.op != Operation.UPLOAD) {
            block(task.key)
            task.oldKey?.let(::block)
        }
    }
    // A move depends on both paths. Do not publish half a directory move across a skipped subtree.
    val moves = tasks.filter { it.oldKey != null }
    do {
        val before = blocked.size
        for (move in moves) {
            val old = checkNotNull(move.oldKey)
            if (unsafe(move.key) || unsafe(old) || move.directory && (move.key in ancestors || old in ancestors)) {
                block(move.key)
                block(old)
            }
        }
    } while (blocked.size != before)
    return tasks.filterTo(linkedSetOf()) { !unsafe(it.key) }
}
