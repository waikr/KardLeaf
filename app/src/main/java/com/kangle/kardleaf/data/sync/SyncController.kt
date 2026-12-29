package com.kangle.kardleaf.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.net.Uri
import android.provider.DocumentsContract
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.repository.RefreshResult
import com.kangle.kardleaf.data.repository.prefs.Backend
import com.kangle.kardleaf.data.repository.prefs.S3Credentials
import com.kangle.kardleaf.data.repository.prefs.SyncForm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal data class CloudVaults(val stamp: String, val names: List<String>)
internal data class SyncPreview(val stamp: String, val plan: SyncPlan, val deep: Boolean = false)
internal enum class SyncAction { PREVIEW, DEEP, CONFIRM, AUTO, IMPORT }
internal data class SyncResult(val message: String, val preview: SyncPreview? = null, val cached: Boolean = false, val changed: Boolean = false)

class SyncController internal constructor(
    private val context: Context,
    private val prefs: PrefsManager,
    private val localAccess: suspend (Boolean, suspend () -> Unit) -> Unit,
    private val openedRoot: (String) -> androidx.documentfile.provider.DocumentFile,
    private val registeredRoot: (String) -> androidx.documentfile.provider.DocumentFile,
    internal val foldersUnlocked: StateFlow<Boolean>,
    private val refresh: suspend (Set<String>, Boolean) -> RefreshResult,
    private val editing: () -> Boolean,
) {
    @Volatile internal var reviewing = false
        set(value) {
            if (!value) scheduledVaults = null
            field = value
        }
    private val settings = prefs.syncPreferences
    private val tempDir get() = File(context.cacheDir, "sync-engine")

    private data class Cache(val stamp: String, val at: Long, val files: Stats)
    private var cache: Cache? = null
    private val putTests = mutableMapOf<String, PutSupport>()
    private val schedule = VaultBatchSchedule(startedPairs)
    @Volatile private var scheduledVaults: Vaults? = null
    private var serverRetryAt = 0L

    private companion object {
        val startedPairs = java.util.Collections.synchronizedSet(mutableSetOf<VaultTarget>())
    }

    private fun putSupport(identity: String) = putTests.getOrPut(identity) { PutSupport() }

    private fun checkRoot(root: String) {
        check(root.isNotEmpty() && prefs.getRootUri() == root) { "笔记库已切换，请重新预览" }
    }

    private suspend fun finishLocal(root: String, vault: VaultFiles, restoreViewport: Boolean = true): RefreshResult? = withContext(NonCancellable + Dispatchers.IO) {
        checkRoot(root)
        if (vault.requiresRecovery()) localAccess(true) {
            checkRoot(root)
            settings.markRefresh(root, true)
            vault.recover()
        }
        if (settings.needsRefresh(root)) {
            checkRoot(root)
            openedRoot(root)
            val result = refresh(vault.writtenNames, restoreViewport)
            check(result.success) { "同步文件已保存，本地缓存刷新失败；下次同步将重试" }
            checkRoot(root)
            settings.markRefresh(root, false)
            result
        } else null
    }

    internal suspend fun retryPendingRefresh(root: String, restoreViewport: Boolean = true): RefreshResult? {
        if (!settings.needsRefresh(root)) return null
        return withContext(Dispatchers.IO) {
            SyncGate.cloudMutex.withLock {
                checkRoot(root)
                // Another owner may already have finished while we waited.
                if (!settings.needsRefresh(root)) return@withLock null
                cache = null
                finishLocal(root, VaultFiles(context, root, openedRoot(root), true, access = localAccess), restoreViewport)
            }
        }
    }

    private fun documentLocation(root: String): SyncLocation {
        val uri = Uri.parse(root)
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: DocumentsContract.getTreeDocumentId(uri)
        return SyncLocation.document(checkNotNull(uri.authority), id)
    }

    private fun SyncForm.remote(name: String, network: SyncNetwork, rules: SyncRules, create: Boolean = true): SyncFiles {
        val support = putSupport(identity("", name))
        return if (backend == Backend.S3) {
            val config = s3.copy(prefix = SyncPaths.prefix(s3.prefix) + name)
            S3Client(config, S3Credentials(accessKey, secret), network = network, support = support)
        } else WebDavFiles(dav.server, dav.user, dav.password, SyncPaths.prefix(dav.folder.trim('/')) + name,
            createRoot = create, nextcloud = options.nextcloud, network = network, support = support, descend = rules::descend)
    }

    private suspend fun SyncForm.discover(newVault: String? = null): CloudVaults {
        val network = SyncNetwork(options.concurrency, options.requestMs)
        val base = remote("", network, SyncRules(), false)
        val names = when (base) {
            is WebDavFiles -> base.vaultNames()
            is S3Client -> base.vaultNames()
            else -> error("未知同步服务")
        }
        val found = uniqueVaultNames(names)
        if (newVault != null && newVault !in found) {
            require(found.none { it.equals(newVault, true) }) { "笔记库重名，请先改名" }
            // S3 needs a directory marker to keep even an empty vault discoverable.
            if (base is S3Client) base.mkdir(newVault)
        }
        return CloudVaults(options.stamp(identity("", "")), found)
    }

    internal suspend fun connect(form: SyncForm): CloudVaults = withContext(Dispatchers.IO) {
        SyncGate.cloudMutex.withLock {
            val connection = form.validated(settings::connection)
            val cloud = connection.discover()
            settings.save(connection)
            cache = null
            cloud
        }
    }

    internal inner class Vaults(val active: String) {
        val registry = prefs.vaultRegistrySnapshot()
        val registered = prefs.getVaults()
        val options = settings.options()
        val targets = selectedVaults(active, registered, settings.backend, settings::configured)
        private val local by lazy { registered.associate { it.uri to documentLocation(it.uri) } }

        fun checkLocation(root: String, name: String, importing: Boolean) {
            SyncPaths.vaultName(name)
            val here = documentLocation(root)
            check(registered.none { (importing || it.uri != root) && it.displayName.equals(name, true) }) {
                "笔记库重名，请先改名"
            }
            check(local.none { (other, path) -> (importing || other != root) && path.overlaps(here) }) {
                "笔记库目录相同或嵌套，请检查选择"
            }
        }
    }

    internal suspend fun importVaults(active: String, cloud: CloudVaults, locations: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val vaults = Vaults(active)
            val used = mutableListOf<SyncLocation>()
            for ((name, root) in locations) {
                require(name in cloud.names)
                vaults.checkLocation(root, name, true)
                val path = documentLocation(root)
                require(used.none { it.overlaps(path) }) { "笔记库目录相同或嵌套，请检查选择" }
                used += path
            }
            val entries = locations.entries.toList()
            runVaultBatch(entries) { (name, root) ->
                run(root, SyncAction.IMPORT, sessionRoot = active, importing = name, cloud = cloud).message
            }.mapIndexed { i, report -> entries[i].key + " · " + report }.joinToString("\n")
        }

    internal suspend fun syncSelected(active: String): String {
        val vaults = Vaults(active)
        if (vaults.targets.isEmpty()) return "请先预览并完成首次同步"
        val names = vaults.registered.associate { it.uri to it.displayName }
        val reports = runVaultBatch(vaults.targets) { target ->
            run(target.root, SyncAction.AUTO, vaults = vaults).message
        }
        return reports.mapIndexed { i, text -> names.getValue(vaults.targets[i].root) + " · " + text }.joinToString("\n")
    }

    internal suspend fun run(
        root: String, action: SyncAction, form: SyncForm? = null, preview: SyncPreview? = null,
        selection: Set<SyncTask> = emptySet(), choices: Map<String, ConflictPolicy> = emptyMap(),
        trigger: Trigger? = null, uploadOnly: Boolean = false, sessionRoot: String = root, vaults: Vaults = Vaults(sessionRoot),
        importing: String? = null, cloud: CloudVaults? = null,
    ): SyncResult = withContext(Dispatchers.IO) {
        SyncGate.cloudMutex.withLock {
            require((action == SyncAction.IMPORT) == (importing != null))
            val automatic = action == SyncAction.AUTO
            val inactive = root != vaults.active
            val index = vaults.registered.indexOfFirst { it.uri == root }
            fun checkSession() {
                check(prefs.getRootUri().orEmpty() == vaults.active && vaults.registry == prefs.vaultRegistrySnapshot()) {
                    "笔记库登记或同步选择已变化"
                }
            }
            checkSession()
            if (trigger != null && reviewing) throw SavePending()
            val name = importing ?: vaults.registered.getOrNull(index)?.displayName ?: error("笔记库登记或同步选择已变化")
            vaults.checkLocation(root, name, importing != null)
            val connection = form?.validated(settings::connection) ?: settings.connection()
            val backend = connection.backend
            val options = connection.options
            if (trigger != null && !options.automatic) return@withLock SyncResult("")
            val started = monotonicMs()
            val label = (if (importing != null) "导入 · " else if (automatic || inactive) "库 " + (index + 1) + " · " else "") + backend.label + (trigger?.let { " ${it.label}" } ?: "")
            var changed = false
            fun log(text: String, running: Boolean, progress: Boolean = false, status: String = "同步中") {
                SyncLog.emit("$label · $text", running, options.snackbar && (trigger != Trigger.RECEIVE || changed), progress, started, status)
            }
            fun detail(text: String) {
                SyncLog.emit("$label · $text", true, false, summary = null)
            }
            fun phase(text: String) {
                val concise = text.substringBeforeLast(" · ").takeIf { text.endsWith("ms") } ?: text
                SyncLog.emit("$label · $text", true, false, summary = "$label · $concise")
            }
            val network = SyncNetwork(options.concurrency, options.requestMs, ::detail)
            var hit = false
            fun result(text: String, value: SyncPreview? = null, status: String = "待确认"): SyncResult {
                if (text.isNotEmpty()) log(text, false, status = status)
                return SyncResult(text, value, hit, changed)
            }
            try {
                options.validate()
                if (!automatic) cache = null
                val identity = connection.identity(root, name)
                val stamp = options.stamp(identity)
                if (action == SyncAction.CONFIRM) check(preview?.stamp == stamp) { "文件或设置已变化，请重新预览" }
                val approved = settings.approved(root, stamp)
                if (!approved && form != null) connection.discover(name)
                if (automatic && !approved)
                    return@withLock result("请先预览并完成首次同步")
                if (importing != null) {
                    check(cloud?.stamp == options.stamp(connection.identity("", "")) && name in connection.discover().names) {
                        "文件或设置已变化，请重新预览"
                    }
                }
                val rules = SyncRules(options.strategy, options.patterns, importing = importing != null)
                val remote = connection.remote(name, network, rules, create = importing == null)
                val underscore = backend != Backend.S3 || connection.s3.syncUnderscore
                log("正在扫描本地和远端", true)
                val checkpoint = if (automatic) SyncGate.checkpoint() else ({})
                val folder = if (inactive) registeredRoot(root) else openedRoot(root)
                suspend fun access(applying: Boolean, block: suspend () -> Unit) {
                    checkSession()
                    suspend fun guarded() {
                        checkSession()
                        check(prefs.markorBatch(root) == null) { "分类加解密尚未完成，请完成转换后再同步" }
                        if (applying) {
                            if (editing()) throw SavePending()
                            if (!settings.needsRefresh(root)) settings.markRefresh(root, true)
                            if (!inactive) SyncGate.activeRoot = root
                        }
                        block()
                    }
                    if (!inactive) localAccess(applying) { guarded() }
                    else SyncGate.fileMutex.withLock {
                        if (applying) withContext(NonCancellable) { guarded() } else guarded()
                    }
                }
                val vault = VaultFiles(context, root, folder, underscore, rules::descend, checkpoint, ::access)
                // Keep the refresh marker for the next activation. The open Room instance,
                // record cache and editor always belong to the open vault.
                if (inactive) {
                    if (vault.requiresRecovery()) access(true) { vault.recover() }
                } else {
                    if (settings.needsRefresh(root) && editing()) throw SavePending()
                    finishLocal(root, vault)
                }
                val dirtyAt = settings.dirtyMs(root)
                val deep = action == SyncAction.DEEP || action == SyncAction.CONFIRM && preview?.deep == true
                val saved = settings.savedPaths(root, dirtyAt)
                check(tempDir.isDirectory || tempDir.mkdirs()) { "无法创建同步临时目录" }
                tempDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
                val prior = cache?.takeIf {
                    !inactive && automatic && trigger == Trigger.EDIT && uploadOnly && options.fast && it.stamp == stamp &&
                        monotonicMs() - it.at < 60_000
                }
                if (!inactive) cache = null
                SyncStore(context.noBackupFilesDir, identity).use { store ->
                    val readAt = monotonicMs()
                    val records = store.read()
                    // Import is additive. A previous registration of this folder cannot imply a deletion.
                    if (importing != null) records.clear()
                    phase("读取配对记录 ${records.size} 项 · ${monotonicMs() - readAt}ms")
                    val engine = SyncEngine(vault, remote, records, tempDir, options.concurrency,
                        phase = { text ->
                            when {
                                text.startsWith("正在校验") -> log(text, true)
                                text.contains("完成 · ") && !text.startsWith("比较") -> detail(text)
                                else -> phase(text)
                            }
                        },
                        comparing = { l, r -> log("正在比较 · 本地 $l · 远端 $r", true) }) {
                        val at = monotonicMs()
                        val changes = records.dirty.size
                        if (importing == null) store.write(it)
                        phase("保存配对记录 $changes 项 · ${monotonicMs() - at}ms")
                    }
                    val plan = engine.plan(rules, options.maxMiB * 1024L * 1024, options.detectMoves, prior?.files, automatic,
                        savedPaths = saved, deep = deep, audit = !deep && !uploadOnly && prior == null,
                        editorUpload = uploadOnly && trigger == Trigger.EDIT) { path ->
                        SyncPaths.included(path, underscore)
                    }
                    checkpoint()
                    checkSession()
                    if (action == SyncAction.CONFIRM) check(preview?.plan == plan) { "文件或设置已变化，请重新预览" }
                    if (!approved && plan.local.isEmpty() && plan.tasks.any { it.op == Operation.REMOVE_REMOTE }) {
                        error("首次同步不能用空目录删除云端文件，请检查同步方向")
                    }
                    if (form != null) settings.save(connection)
                    if (importing != null) {
                        check(plan.tasks.all { it.key !in plan.local && (it.op == Operation.DOWNLOAD || it.op == Operation.CREATE_LOCAL) }) {
                            "目标目录已有不同内容，请选择空目录"
                        }
                    }
                    fun completePair() {
                        if (importing != null) {
                            store.write(records)
                            prefs.registerVault(root, name)
                        }
                        if (!automatic) settings.approve(root, stamp)
                    }
                    hit = engine.cacheHit
                    fun rememberRemote() {
                        // A direct stat of a few edited files is never a full remote inventory.
                        if (inactive || !options.fast || engine.singleEdit && prior == null) return
                        val at = monotonicMs()
                        val scanned = if (hit) checkNotNull(prior).at else started
                        val files = checkNotNull(engine.latestRemote)
                        cache = Cache(stamp, scanned,
                            if (engine.singleEdit) checkNotNull(prior).files + files else files)
                        phase("刷新远端清单缓存 · ${monotonicMs() - at}ms")
                    }
                    val current = SyncPreview(stamp, plan, deep)
                    if (plan.tasks.isEmpty()) {
                        completePair()
                        rememberRemote()
                        if (!hit) settings.handled(root, dirtyAt)
                        return@withLock result(when {
                            hit -> "快速检查完成 · 已使用缓存"
                            deep -> "同步范围内的文件内容已校验，未发现差异"
                            else -> "清单检查完成，未发现待同步项"
                        }, status = if (deep) "校验通过" else "无需同步")
                    }
                    if (action == SyncAction.PREVIEW || action == SyncAction.DEEP) return@withLock result(plan.summary(), current)
                    val onlyUploads = automatic && (uploadOnly || editing())
                    val selected = when (action) {
                        SyncAction.AUTO -> plan.automaticTasks(onlyUploads)
                        SyncAction.IMPORT -> plan.tasks.toSet()
                        else -> selection
                    }
                    if (automatic && selected.isEmpty()) {
                        return@withLock result("跳过 ${plan.tasks.size} 项" + if (onlyUploads) "，编辑结束后再检查" else "，请手动预览确认",
                            status = if (onlyUploads) "稍后同步" else "待确认")
                    }
                    require(selected.isNotEmpty() && plan.tasks.toSet().containsAll(selected)) { "请勾选同步操作" }
                    log("准备执行 ${selected.size} 项 · 本地 ${plan.local.size} · 远端 ${plan.remote.size}", true)
                    val count = try {
                        engine.execute(plan, selected, options.policy, choices) { task, index, total ->
                            checkSession()
                            checkpoint()
                            if (automatic && task.op != Operation.UPLOAD && editing()) throw SavePending()
                            log("${task.op.label} $index/$total", true, progress = index > 1)
                        }
                    } finally {
                        try {
                            if (!inactive && SyncGate.activeRoot == root) {
                                log("正在刷新笔记、历史和任务", true)
                                val at = monotonicMs()
                                if (editing()) throw SavePending()
                                finishLocal(root, vault)
                                phase("刷新本地缓存 · ${monotonicMs() - at}ms")
                            }
                        } finally { if (!inactive) SyncGate.activeRoot = null }
                    }
                    currentCoroutineContext().ensureActive()
                    checkSession()
                    changed = count > 0
                    val skipped = plan.tasks.size - count
                    if (skipped == 0) {
                        if (!hit || engine.singleEdit) settings.handled(root, dirtyAt)
                        completePair()
                        rememberRemote()
                    }
                    result("完成 $count 项" + when {
                        skipped == 0 -> ""
                        onlyUploads -> "，其余 $skipped 项编辑结束后再检查"
                        else -> "，跳过 $skipped 项，请预览确认"
                    }, status = when {
                        skipped == 0 -> "已同步 $count 项"
                        onlyUploads -> "部分完成"
                        else -> "待确认"
                    })
                }
            } catch (e: CancellationException) {
                if (!automatic || SyncLog.notice.value?.running == true) log("已取消，已完成的操作保留", false, status = "已取消")
                throw e
            } catch (e: Exception) {
                if (!inactive) cache = null
                log(syncError(e), false, status = if (e is SavePending) "稍后同步" else "同步未完成")
                throw e
            } finally {
                if (automatic) serverRetryAt = network.retryAt
                detail(network.summary())
            }
        }
    }

    internal suspend fun foreground(ready: () -> Boolean) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val restored = AtomicBoolean(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var offline = runCatching { manager?.activeNetwork == null }.getOrDefault(false)
            override fun onLost(network: Network) { offline = true }
            override fun onAvailable(network: Network) {
                if (offline) restored.set(true)
                offline = false
            }
        }
        val registered = manager != null && runCatching {
            if (Build.VERSION.SDK_INT >= 24) manager.registerDefaultNetworkCallback(callback)
            else manager.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        }.isSuccess
        try {
            foregroundLoop(ready, restored)
        } finally {
            if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
        }
    }

    private suspend fun foregroundLoop(ready: () -> Boolean, restored: AtomicBoolean) {
        var resumed = true
        var recoveryDue = 0L
        while (true) {
            delay(500)
            val root = prefs.getRootUri() ?: continue
            if (!ready() || SyncGate.cloudMutex.isLocked || reviewing) continue
            val now = monotonicMs()
            var waitingForRefresh = settings.needsRefresh(root)
            if (waitingForRefresh) {
                cache = null
                if (now >= recoveryDue && !editing()) {
                    try {
                        retryPendingRefresh(root)
                        waitingForRefresh = false
                        recoveryDue = 0L
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        recoveryDue = now + 30_000
                        SyncLog.emit(syncError(e), false, false)
                    }
                }
            }
            val vaults = scheduledVaults?.takeIf { it.active == root && it.registry == prefs.vaultRegistrySnapshot() }
                ?: Vaults(root).also { scheduledVaults = it }
            val targets = when {
                !vaults.options.automatic -> emptyList()
                waitingForRefresh -> vaults.targets.filterNot { it.root == root }
                else -> vaults.targets
            }
            val busy = editing()
            val online = !busy && restored.getAndSet(false)
            if (online || targets.isEmpty()) cache = null
            val turns = schedule.due(now, root, targets, busy, resumed, online, vaults.options, settings::dirtyMs)
            resumed = false
            if (turns.isEmpty()) continue
            runVaultBatch(turns, failed = { turn, e ->
                schedule.failure(turn, monotonicMs(), e is SavePending || e.cause is SavePending, serverRetryAt)
            }) { turn ->
                if (reviewing || !ready() || vaults !== scheduledVaults || root != prefs.getRootUri() ||
                    (!busy && editing())) return@runVaultBatch ""
                serverRetryAt = 0L
                val result = run(turn.target.root, SyncAction.AUTO,
                    trigger = turn.trigger, uploadOnly = busy, vaults = vaults)
                schedule.success(turn, monotonicMs(), busy || editing(), result)
                result.message
            }
        }
    }
}
