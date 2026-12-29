package com.kangle.kardleaf.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Snackbar
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.zIndex
import com.kangle.kardleaf.data.repository.MarkorBatch
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.kangle.kardleaf.data.repository.FolderLock
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.repository.isJenc
import com.kangle.kardleaf.data.task.TaskMarkdownStore
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

internal enum class MarkorAction(val label: String) {
    Password("解锁笔记"), Encrypt("加密"), Decrypt("解密"),
}

internal data class MarkorRequest(
    val path: String,
    val action: MarkorAction,
    val folder: Boolean = false,
    val retry: Boolean = false,
    val resume: MarkorBatch? = null,
)

@Composable
internal fun noteConversion(path: String): MarkorRequest? {
    val context = LocalContext.current
    val task = remember(context) { TaskMarkdownStore.managedNotePath(PrefsManager(context)) }
    return noteConversion(path, task)
}

internal fun noteConversion(path: String, task: String): MarkorRequest? = when {
    path == task || FolderLock.encrypted(FolderLock.parent(path)) -> null
    path.isJenc() -> MarkorRequest(path, MarkorAction.Decrypt)
    else -> MarkorRequest(path, MarkorAction.Encrypt)
}

internal data class MarkorProgress(val text: String, val folder: String? = null)
internal val LocalMarkorAction = staticCompositionLocalOf<(MarkorRequest) -> Unit> { {} }

@Composable
internal fun MarkorDialogs(vm: MainViewModel) {
    val pending by vm.markorRequest.collectAsState()
    val progress by vm.markorProgress.collectAsState()
    val markorResult by vm.markorResult.collectAsState()
    val error by vm.repository.protectionError.collectAsState()
    val result = markorResult ?: error
    val interrupted by vm.interruptedMarkor.collectAsState()
    val notice by vm.markorNotice.collectAsState()
    // This composition only exists after the application lock has been released.
    val automatic by vm.repository.automaticEncryption.collectAsState()
    val batch = interrupted
    if (batch != null || automatic.isNotEmpty()) {
        val indexing by vm.repository.isIndexing.collectAsState()
        val editing by vm.isEditorOpen.collectAsState()
        val opening by vm.isOpeningNoteContent.collectAsState()
        val loading by vm.isLoading.collectAsState()
        val screen by vm.currentScreen.collectAsState()
        if (!editing && !opening && !loading && !indexing && !vm.folderLocks.moving && screen == MainViewModel.Screen.Dashboard &&
            pending == null && result == null && progress == null
        ) {
            LaunchedEffect(batch, automatic) {
                if (batch != null) vm.resumeMarkor(batch) else automatic.firstOrNull()?.let(vm::runAutomaticEncryption)
            }
        }
    }
    val message = progress?.takeIf { it.folder != null }?.text ?: notice
    if (message != null) {
        LaunchedEffect(notice) {
            if (notice != null) {
                delay(2500)
                vm.markorNotice.value = null
            }
        }
        Box(
            Modifier.fillMaxSize().zIndex(1f).navigationBarsPadding().imePadding().padding(horizontal = 20.dp, vertical = 88.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Snackbar(
                shape = RoundedCornerShape(24.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) { Text(message) }
        }
        if (progress != null) return
    }
    if (progress != null || result != null) {
        val dismiss = {
            if (progress == null) {
                if (markorResult != null) vm.markorResult.value = null else vm.repository.protectionError.value = null
            }
        }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Markor 文件加密") },
            text = { Text(progress?.text ?: result.orEmpty()) },
            confirmButton = { if (progress == null) TextButton(onClick = dismiss) { Text("知道了") } },
        )
        return
    }
    val request = pending ?: return
    val dismiss = vm::dismissMarkor
    if (request.action == MarkorAction.Password && request.path.isEmpty()) {
        MarkorPasswordManager(vm, dismiss)
        return
    }
    var savePassword by remember(request) { mutableStateOf(request.resume == null) }
    val action = request.action
    var password by remember(request) { mutableStateOf("") }
    var confirm by remember(request) { mutableStateOf("") }
    val opening = action == MarkorAction.Password || action == MarkorAction.Decrypt
    val askPassword = request.retry || action == MarkorAction.Password ||
        if (opening) !vm.repository.hasMarkorPassword else vm.repository.markorPasswords.isEmpty()
    val repeat = askPassword && !opening
    val ready = (!askPassword || password.isNotEmpty()) && (!repeat || password == confirm)
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (request.resume != null) "继续" + action.label else action.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (request.path.isNotBlank()) Text(FolderLock.displayPath(request.path), style = MaterialTheme.typography.titleSmall)
                if (askPassword) {
                    if (request.retry) Text("密码错误，请输入其他密码", color = MaterialTheme.colorScheme.error)
                    if (repeat) Text("设置本笔记库的默认加密密码。请妥善保管，忘记后无法恢复。")
                    PasswordField(password, "加密密码") { password = it }
                    if (repeat) PasswordField(confirm, "再次输入密码") { confirm = it }
                    if (opening) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(savePassword, { savePassword = it })
                            Text("在本机记住密码")
                        }
                        if (!savePassword) Text("仅本次使用笔记库时有效")
                    }
                }
                when (action) {
                    MarkorAction.Encrypt ->
                        Text("加密正文、历史和备注。文件名、附件和本机数据库仍为明文。常规备份不含加密记录，请保留完整笔记库。")
                    MarkorAction.Decrypt -> Text("转换后正文、历史和备注将以明文保存。")
                    MarkorAction.Password -> Unit
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ready, onClick = { vm.runMarkor(request, if (askPassword) password else "", savePassword) }) {
                Text(action.label)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
private fun PasswordField(value: String, label: String, update: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, update, label = { Text(label) }, singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    if (visible) "隐藏密码" else "查看密码")
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

@Composable
internal fun CreateFolderPasswordDialog(path: String, onCancel: () -> Unit, onSave: (String) -> Unit) {
    var password by remember(path) { mutableStateOf("") }
    var confirm by remember(path) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("创建加密密码") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("保存后将使用此默认密码加密并隐藏「${FolderLock.displayPath(path)}」。请妥善保管，忘记后无法恢复。")
                PasswordField(password, "加密密码") { password = it }
                PasswordField(confirm, "再次输入密码") { confirm = it }
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotEmpty() && password == confirm, onClick = { onSave(password) }) {
                Text("保存并加密")
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

@Composable
private fun MarkorPasswordManager(vm: MainViewModel, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var passwords by remember { mutableStateOf(vm.repository.markorPasswords) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val index = editing
    val adding = index == passwords.size
    var password by remember(index) { mutableStateOf(index?.let(passwords::getOrNull).orEmpty()) }
    var confirm by remember(index) { mutableStateOf("") }
    fun back() {
        if (busy) return
        error = null
        when {
            deleting -> deleting = false
            index != null -> editing = null
            else -> dismiss()
        }
    }
    fun save(updated: List<String>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                vm.repository.setMarkorPasswords(updated)
                passwords = updated
                error = null
                editing = null
                deleting = false
            } catch (e: Exception) {
                error = e.message ?: "密码保存失败"
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = ::back,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(when {
            deleting -> "删除本机密码？"
            adding -> "添加加密密码"
            index != null -> "修改本机密码"
            else -> "加密密码"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("修改或删除本机密码不会更改已有文件的密码。请保留原密码。", style = MaterialTheme.typography.bodyMedium)
                if (index == null) {
                    Text("从上到下尝试解密。加密时使用第一项。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    passwords.indices.forEach { i ->
                        fun move(to: Int) = save(passwords.toMutableList().apply { add(to, removeAt(i)) })
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { editing = i }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                Text(if (i == 0) "默认密码" else "密码 ${i + 1}")
                                Text("  ••••")
                            }
                            IconButton(onClick = { move(i - 1) }, enabled = !busy && i > 0) {
                                Icon(Icons.Outlined.KeyboardArrowUp, "上移")
                            }
                            IconButton(onClick = { move(i + 1) }, enabled = !busy && i < passwords.lastIndex) {
                                Icon(Icons.Outlined.KeyboardArrowDown, "下移")
                            }
                        }
                    }
                    if (passwords.isNotEmpty()) Text("点按密码可查看、修改或删除", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { editing = passwords.size }, enabled = !busy) { Text("添加密码") }
                } else if (!deleting) {
                    PasswordField(password, "加密密码") { password = it }
                    PasswordField(confirm, "再次输入密码") { confirm = it }
                    if (!adding) TextButton(onClick = { deleting = true }, enabled = !busy) {
                        Text("删除本机密码", color = MaterialTheme.colorScheme.error)
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (index == null || deleting || password.isNotEmpty() && password == confirm),
                onClick = {
                    when {
                        index == null -> dismiss()
                        deleting -> save(passwords.toMutableList().apply { removeAt(index) })
                        adding -> save(passwords + password)
                        else -> save(passwords.toMutableList().apply { set(index, password) })
                    }
                }) { Text(if (index == null) "完成" else if (deleting) "删除" else "保存") }
        },
        dismissButton = { if (index != null) TextButton(onClick = ::back) { Text("取消") } },
    )
}
