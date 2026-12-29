package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.VaultInfo
import com.kangle.kardleaf.data.repository.prefs.Backend
import com.kangle.kardleaf.data.repository.prefs.SyncOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class VaultTarget(val root: String, val backend: Backend)

internal fun selectedVaults(active: String, registered: List<VaultInfo>, backend: Backend?, paired: (String) -> Boolean) =
    if (backend == null) emptyList() else registered.filter { paired(it.uri) }
        .sortedBy { it.uri != active }.map { VaultTarget(it.uri, backend) }

internal fun uniqueVaultNames(names: List<String>): List<String> {
    names.forEach(SyncPaths::vaultName)
    require(names.distinctBy { it.lowercase() }.size == names.size) { "笔记库重名，请先改名" }
    return names.sorted()
}

internal class SyncLocation(private val storage: String, private val path: List<String>) {
    fun contains(other: SyncLocation): Boolean = storage == other.storage &&
        path.size <= other.path.size && path.indices.all { path[it] == other.path[it] }

    fun overlaps(other: SyncLocation) = contains(other) || other.contains(this)

    companion object {
        fun document(authority: String, id: String): SyncLocation {
            val parts = id.replaceFirst(':', '/').trim('/').split('/').filter { it.isNotEmpty() }
            return SyncLocation(authority, parts)
        }
    }
}

internal data class VaultTurn(val target: VaultTarget, val dirty: Long, val trigger: Trigger)

// Any due vault starts one ordered pass. Backoff and acknowledged saves belong to the
// individual vault. During editing, only the open vault may take the upload shortcut.
internal class VaultBatchSchedule(
    private val started: MutableSet<VaultTarget> = mutableSetOf(),
) {
    private val schedules = mutableMapOf<VaultTarget, SyncSchedule>()
    private var previous: SyncOptions? = null

    fun due(
        now: Long, active: String, targets: List<VaultTarget>, editing: Boolean,
        resumed: Boolean, reconnected: Boolean, options: SyncOptions, dirty: (String) -> Long,
    ): List<VaultTurn> {
        if (options != previous) {
            schedules.clear()
            previous = options
        }
        schedules.keys.retainAll(targets.toSet())
        val ready = mutableListOf<VaultTurn>()
        var triggered = false
        for (target in targets) {
            val queue = schedules[target]?.also { if (resumed) it.resume(now) }
                ?: SyncSchedule(target in started).also { it.resume(now); schedules[target] = it }
            if (reconnected) queue.reconnected(now, options)
            if (editing && target.root != active) continue
            val time = dirty(target.root)
            val trigger = queue.due(now, options, time, editing)
            if (trigger != null) triggered = true
            if (queue.canJoin(now)) ready += VaultTurn(target, time, trigger ?: Trigger.RECEIVE)
        }
        return if (triggered) ready else emptyList()
    }

    fun success(turn: VaultTurn, now: Long, editing: Boolean, result: SyncResult) {
        if (turn.trigger == Trigger.START) started.add(turn.target)
        schedules.getValue(turn.target).success(now, turn.dirty, editing, result.cached, result.changed)
    }

    fun failure(turn: VaultTurn, now: Long, saving: Boolean, retryAt: Long) {
        schedules.getValue(turn.target).failure(now, saving, retryAt)
    }
}

// A broken connection or missing grant must not starve later vaults. Cancellation
// (including an Activity stopping during a vault switch) ends the entire pass.
internal suspend fun <T> runVaultBatch(
    targets: List<T>, failed: (T, Exception) -> Unit = { _, _ -> }, run: suspend (T) -> String,
): List<String> = targets.map { target ->
    currentCoroutineContext().ensureActive()
    try { run(target) }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        failed(target, e)
        "未完成 · " + syncError(e)
    }
}
