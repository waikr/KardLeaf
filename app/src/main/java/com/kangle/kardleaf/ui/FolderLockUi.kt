package com.kangle.kardleaf.ui

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kangle.kardleaf.data.repository.FolderProtection
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.fragment.app.FragmentActivity
import com.kangle.kardleaf.data.repository.FolderLock
import com.kangle.kardleaf.data.repository.FolderPin
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.repository.RoomNoteRepository
import com.kangle.kardleaf.widget.DailyNoteWidgetProvider
import com.kangle.kardleaf.widget.NoteListWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalFolderLocks = staticCompositionLocalOf<FolderLocks> { error("Missing file tree lock session") }

internal class FolderLocks(
    private val repository: RoomNoteRepository,
    private val prefs: PrefsManager,
    private val scope: CoroutineScope,
    private val readyToChange: () -> Boolean,
    private val onRelock: () -> Boolean,
    val onMoved: (String, String) -> Unit,
) {
    class Request(val resumeEditor: Boolean, val success: () -> Unit = {})

    val labels = repository.getLabels()
    val hasDefaultPassword get() = repository.markorPasswords.isNotEmpty()
    val hasPassword get() = repository.hasMarkorPassword
    var managing by mutableStateOf(false)
    var choosing by mutableStateOf(false)
    var progress by mutableStateOf("")
    val unlocked = repository.foldersUnlocked
    var request by mutableStateOf<Request?>(null)
        private set
    var changePath by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var revision by mutableStateOf(0)
        private set
    private var stoppedAt: Long? = null
    private var timeout: Job? = null
    var moving by mutableStateOf(false)
        private set

    fun unlock(after: () -> Unit = {}) {
        if (request != null) return
        if (unlocked.value) after() else request = Request(false, after)
    }

    fun cancel() {
        if (request?.resumeEditor != true) request = null
    }

    fun accept(current: Request) {
        if (request !== current || stoppedAt != null) return
        request = null
        unlocked.value = true
        current.success()
    }

    fun canChange(path: String) = FolderLock.destination(path, prefs.getTrashFolderName()) != null

    fun needsSetup() = prefs.folderPinHash() == null

    suspend fun verify(pin: String): Boolean = withContext(Dispatchers.Default) {
        val saved = prefs.folderPinHash()
        if (saved == null) prefs.saveFolderPinHash(FolderPin.create(pin)) else FolderPin.matches(pin, saved)
    }

    fun manage(path: String? = null) {
        unlock {
            managing = true
            changePath = path
        }
    }

    fun confirmChange(path: String, strategy: FolderProtection, newPassword: String? = null) {
        if (moving || !unlocked.value) return
        changePath = null
        managing = false
        val remove = FolderLock.isRoot(path)
        moving = true
        progress = "正在更新分类，请稍候…"
        scope.launch {
            try {
                check(readyToChange()) { "请先退出编辑或任务页，等待保存和刷新完成后重试" }
                val destination = repository.changeFolderLock(path, strategy, newPassword) { done, total ->
                    progress = (if (remove) "正在解密" else "正在加密") + " · $done / $total 篇"
                }
                onMoved(path, destination)
                notice = when {
                    remove -> "已解除分类保护"
                    repository.protectionError.value != null -> "已添加分类保护，文件加密未完成"
                    else -> "已添加隐私分类"
                }
            } catch (error: IllegalStateException) {
                val message = error.message ?: "分类更新失败"
                if (remove && strategy == FolderProtection.Encrypted) repository.protectionError.value = message
                else notice = message
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                notice = "分类更新失败，请检查文件权限后刷新笔记库"
            } finally {
                moving = false
            }
        }
    }

    fun lock() {
        changePath = null
        managing = false
        choosing = false
        val resumeEditor = if (unlocked.value) {
            unlocked.value = false
            scope.launch(Dispatchers.IO) { repository.clearFolderSessionCaches() }
            onRelock().also { if (!it) revision++ }
        } else {
            request?.resumeEditor == true
        }
        // Keep unsaved edits covered, but invalidate any earlier PIN or biometric callback.
        request = if (resumeEditor) Request(true) else null
    }

    fun background() {
        stoppedAt = SystemClock.elapsedRealtime()
        timeout?.cancel()
        timeout = scope.launch {
            delay(FolderLock.TIMEOUT_MS)
            lock()
        }
    }

    fun foreground() {
        timeout?.cancel()
        stoppedAt?.let { if (FolderLock.expired(it, SystemClock.elapsedRealtime())) lock() }
        stoppedAt = null
    }
}

@Composable
internal fun FolderLockDialogs(locks: FolderLocks, activity: FragmentActivity, managePasswords: () -> Unit) {
    val context = LocalContext.current
    val unlocked by locks.unlocked.collectAsState()
    DisposableEffect(unlocked, activity) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val added = unlocked && (activity.window.attributes.flags and flag) == 0
        if (added) activity.window.addFlags(flag)
        onDispose { if (added) activity.window.clearFlags(flag) }
    }
    locks.notice?.let { message ->
        LaunchedEffect(message) {
            context.showToast(message)
            NoteListWidgetProvider.refreshAllWidgets(context.applicationContext)
            DailyNoteWidgetProvider.refreshAllWidgets(context.applicationContext)
            locks.notice = null
        }
    }
    if (locks.moving) {
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            text = { Text(locks.progress) },
        )
    }
    if (unlocked && locks.managing) PrivacyFolders(locks, managePasswords)
    locks.request?.let { request ->
        key(request) {
            val setup = remember { locks.needsSetup() }
            val biometric = remember { !setup && isBiometricUnlockAvailable(activity) }
            var first by remember { mutableStateOf<String?>(null) }
            var pin by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()
            fun submit(value: String) {
                if (busy || value.length != 4) return
                pin = ""
                if (setup && first == null) {
                    first = value
                } else if (setup && first != value) {
                    first = null
                    error = "两次密码不一致，请重新设置"
                } else {
                    busy = true
                    scope.launch {
                        val valid = runCatching { locks.verify(value) }.getOrDefault(false)
                        busy = false
                        if (valid) locks.accept(request)
                        else error = if (setup) "密码保存失败，请重试" else "密码错误，请重试"
                    }
                }
            }
            fun fingerprint() {
                showBiometricUnlockPrompt(
                    activity, "解锁分类", "验证后可访问本笔记库的所有锁定分类",
                    onSuccess = { locks.accept(request) },
                    onError = { error = it },
                )
            }
            DisposableEffect(activity, biometric) {
                var prompted = false
                val observer = LifecycleEventObserver { _, event ->
                    if (biometric && !prompted && event == Lifecycle.Event.ON_RESUME) {
                        prompted = true
                        fingerprint()
                    }
                }
                activity.lifecycle.addObserver(observer)
                onDispose { activity.lifecycle.removeObserver(observer) }
            }
            Dialog(
                onDismissRequest = locks::cancel,
                properties = DialogProperties(
                    dismissOnBackPress = !request.resumeEditor,
                    dismissOnClickOutside = false,
                    usePlatformDefaultWidth = false,
                    securePolicy = SecureFlagPolicy.SecureOn,
                ),
            ) {
                PasswordLockCardScreen(
                    screenTitle = "隐私锁",
                    headline = when {
                        !setup -> "解锁分类"
                        first == null -> "设置隐私锁密码"
                        else -> "再次输入隐私锁密码"
                    },
                    description = if (setup) "隐私分类共用一个四位密码，与应用锁和加密密码独立。"
                        else "验证后可访问本笔记库的所有锁定分类。",
                    passwordLabel = "隐私锁密码",
                    password = pin,
                    onPasswordChange = { if (!busy) { pin = it; error = null } },
                    primaryButtonText = "确认",
                    onPasswordSubmit = { submit(pin) },
                    onSimplePasswordComplete = ::submit,
                    errorMessage = error,
                    biometricAvailable = biometric,
                    onBiometricUnlock = ::fingerprint,
                    onBack = if (request.resumeEditor) null else locks::cancel,
                    passwordInputMode = PrefsManager.PasswordInputMode.SIMPLE,
                )
            }
        }
    }
}

@Composable
internal fun LockedFolderPlaceholder(locks: FolderLocks) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.clickable { locks.unlock() }.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Text("当前为锁定分类项", style = MaterialTheme.typography.titleMedium)
            Text("点击解锁", color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun PrivacyFolders(locks: FolderLocks, managePasswords: () -> Unit) {
    val labels by locks.labels.collectAsState(initial = emptyList())
    val path = locks.changePath
    if (locks.choosing) {
        FileTreePickerDialog(
            title = "选择分类",
            nodes = remember(labels) { buildFileTreePickerFolderNodes(labels.filter { !FolderLock.contains(it) && locks.canChange(it) }) },
            selectedId = path,
            onSelect = { locks.changePath = it.id; locks.choosing = false },
            onDismiss = { locks.choosing = false },
        )
    } else if (path == null) {
        val roots = remember(labels) { labels.filter(FolderLock::isRoot).sortedBy(FolderLock::displayPath) }
        AlertDialog(
            onDismissRequest = { locks.managing = false },
            icon = { Icon(Icons.Outlined.Lock, null) },
            title = { Text("隐私仓库") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (roots.isEmpty()) "选择一个分类，隐藏它或加密其中的笔记。"
                        else "已保护 ${roots.size} 个分类 · 仅隐藏的文件仍是明文",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    roots.forEach { root ->
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(FolderLock.displayPath(root), style = MaterialTheme.typography.titleSmall)
                                    Text(if (FolderLock.encrypted(root)) "笔记已加密" else "仅隐藏",
                                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                TextButton(onClick = { locks.changePath = root }) { Text("解除保护") }
                            }
                        }
                    }
                }
            },
            confirmButton = { Button(onClick = { locks.choosing = true }) { Text("添加隐私分类") } },
            dismissButton = { TextButton(onClick = locks::lock) { Text("全部上锁") } },
        )
    } else {
        val remove = FolderLock.isRoot(path)
        var strategy by remember(path) { mutableStateOf(FolderLock.protection(path) ?: FolderProtection.Hidden) }
        var creatingPassword by remember(path) { mutableStateOf(false) }
        if (creatingPassword) {
            CreateFolderPasswordDialog(path, onCancel = { creatingPassword = false }) { password ->
                locks.confirmChange(path, FolderProtection.Encrypted, password)
            }
            return
        }
        val needsPassword = strategy == FolderProtection.Encrypted && !(if (remove) locks.hasPassword else locks.hasDefaultPassword)
        AlertDialog(
            onDismissRequest = { locks.changePath = null },
            title = { Text(if (remove) "解除分类保护？" else "添加隐私分类") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (remove) {
                        Text("「" + FolderLock.displayPath(path) + "」将恢复普通目录名称，内部笔记将公开显示。")
                        if (strategy == FolderProtection.Encrypted) {
                            Text("将批量解密此分类及子分类中的所有加密笔记，包括原先单独加密的笔记、归档、对应回收站记录、历史和备注。解密后将以明文保存。")
                        }
                    } else {
                        TextButton(onClick = { locks.choosing = true }) { Text("选择分类　" + FolderLock.displayPath(path)) }
                        Text("保护方式", style = MaterialTheme.typography.titleSmall)
                        FolderProtection.entries.forEach { option ->
                            Row(Modifier.fillMaxWidth().clickable { strategy = option }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(strategy == option, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                Text(if (option == FolderProtection.Hidden) "隐藏文件夹，内部文件保持明文" else "加密笔记并隐藏文件夹")
                            }
                        }
                        if (strategy == FolderProtection.Encrypted) Text("使用默认加密密码加密笔记、历史和备注。文件名、附件和本机数据库仍为明文。")
                    }
                    if (needsPassword && remove) Text("请先添加本笔记库的文件加密密码。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                if (needsPassword && !remove) {
                    TextButton(onClick = { creatingPassword = true }) { Text("加密并隐藏") }
                } else if (needsPassword) {
                    TextButton(onClick = { locks.changePath = null; locks.managing = false; managePasswords() }) { Text("管理加密密码") }
                } else {
                    TextButton(onClick = { locks.confirmChange(path, strategy) }) {
                        Text(if (remove) "解除保护" else if (strategy == FolderProtection.Hidden) "隐藏分类" else "加密并隐藏")
                    }
                }
            },
            dismissButton = { TextButton(onClick = { locks.changePath = null }) { Text("取消") } },
        )
    }
}
