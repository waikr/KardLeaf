package com.kangle.kardleaf.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.kangle.kardleaf.data.repository.FolderLock
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.repository.VaultInfo
import com.kangle.kardleaf.data.repository.prefs.S3Settings
import com.kangle.kardleaf.data.repository.prefs.SyncForm
import com.kangle.kardleaf.data.repository.prefs.Backend
import com.kangle.kardleaf.data.repository.prefs.DavSettings
import com.kangle.kardleaf.data.sync.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun SyncSettingsPage(
    prefs: PrefsManager, controller: SyncController?, vaults: List<VaultInfo>,
    onImported: () -> Unit, onOpen: (VaultInfo) -> Unit, visible: Boolean = true,
) {
    if (controller == null) return
    val active = prefs.getRootUri().orEmpty()
    val store = prefs.syncPreferences
    val saved = remember { runCatching { store.connection() }.getOrNull() }
    var backend by remember { mutableStateOf(saved?.backend ?: Backend.WEBDAV) }
    val useS3 = backend == Backend.S3
    var root by remember { mutableStateOf(active) }
    var cloud by remember { mutableStateOf<CloudVaults?>(null) }
    var options by remember { mutableStateOf(store.options()) }
    var concurrency by remember { mutableStateOf(options.concurrency.toString()) }
    var requestMs by remember { mutableStateOf(options.requestMs.toString()) }
    var startupSec by remember { mutableStateOf(options.startupSec.toString()) }
    var focusSec by remember { mutableStateOf(options.focusSec.toString()) }
    var debounceSec by remember { mutableStateOf(options.debounceSec.toString()) }
    var interval by remember { mutableStateOf(options.interval.toString()) }
    var size by remember { mutableStateOf(options.maxMiB.toString()) }
    val dav = remember { saved?.dav ?: DavSettings("", "", "", "KardLeaf") }
    var server by remember { mutableStateOf(dav.server) }
    var user by remember { mutableStateOf(dav.user) }
    var password by remember { mutableStateOf(dav.password) }
    var folder by remember { mutableStateOf(dav.folder) }
    var s3 by remember { mutableStateOf(saved?.s3 ?: S3Settings()) }
    var access by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var running by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<SyncPreview?>(null) }
    var connectionOpen by remember { mutableStateOf(saved == null) }
    var rulesOpen by remember { mutableStateOf(false) }
    var scheduleOpen by remember { mutableStateOf(false) }
    var transferOpen by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(options.patterns.isNotEmpty() || options.maxMiB > 0) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, controller) {
        controller.reviewing = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { running?.cancel(); preview = null }
        }
        lifecycle.addObserver(observer)
        onDispose { controller.reviewing = false; lifecycle.removeObserver(observer); running?.cancel() }
    }
    val idle = running == null
    fun launchSync(work: suspend () -> SyncResult) {
        if (running != null) return
        preview = null
        message = ""
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = work()
                message = result.message
                preview = result.preview
                access = ""
                secret = ""
            } catch (e: CancellationException) {
                message = "已取消，已完成的操作保留"
                throw e
            } catch (e: Exception) {
                message = syncError(e)
            } finally { running = null }
        }
        running = job
        job.start()
    }
    fun form() = SyncForm(backend,
            options.copy(interval = if (options.scheduled) interval.toIntOrNull() ?: -1 else options.interval,
                concurrency = concurrency.toIntOrNull() ?: -1, requestMs = requestMs.toIntOrNull() ?: -1,
                startupSec = if (options.startup) startupSec.toIntOrNull() ?: -1 else options.startupSec,
                focusSec = if (options.focus) focusSec.toIntOrNull() ?: -1 else options.focusSec,
                debounceSec = if (options.realtime) debounceSec.toIntOrNull() ?: -1 else options.debounceSec,
                maxMiB = size.toIntOrNull() ?: -1),
            DavSettings(server.trim(), user.trim(), password, folder.trim().trim('/')), s3.copy(endpoint = s3.endpoint.trim(),
                region = s3.region.trim(), bucket = s3.bucket.trim(), prefix = s3.prefix.trim()), access.trim(), secret.trim(),
        )
    fun previewVault(uri: String, deep: Boolean = false) {
        root = uri
        launchSync {
            controller.run(uri, if (deep) SyncAction.DEEP else SyncAction.PREVIEW, form(), sessionRoot = active)
        }
    }

    if (!visible) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SyncSection("云端连接", backend.label, connectionOpen, { connectionOpen = !connectionOpen }) {
            SettingsPageText("所有库共用连接。请选择专用根目录，每个一级文件夹对应一个笔记库。")
            SyncChoice("同步服务", backend, Backend.entries, { it.label }, idle) { backend = it }
            if (useS3) {
                SyncField("Endpoint（HTTP 或 HTTPS）", s3.endpoint, idle) {
                    if (it != s3.endpoint) { access = ""; secret = "" }
                    s3 = s3.copy(endpoint = it)
                }
                SyncField("Region", s3.region, idle) { s3 = s3.copy(region = it) }
                SyncField("Bucket", s3.bucket, idle) { s3 = s3.copy(bucket = it) }
                SyncField("根目录 Prefix（留空使用桶根目录）", s3.prefix, idle) { s3 = s3.copy(prefix = it) }
                if (store.backend == Backend.S3) Text("密钥已保存。两项留空可沿用原密钥。")
                SyncField("Access Key ID", access, idle, secret = true) { access = it }
                SyncField("Secret Access Key", secret, idle, secret = true) { secret = it }
                SyncSwitch("使用路径式地址（Force Path Style）", s3.forcePathStyle, idle) { s3 = s3.copy(forcePathStyle = it) }
                SyncSwitch("同步下划线开头的文件和目录", s3.syncUnderscore, idle) { s3 = s3.copy(syncUnderscore = it) }
            } else {
                SyncField("WebDAV 地址", server, idle) {
                    if (server != it && password.isNotEmpty()) password = ""
                    server = it
                }
                SyncField("用户名", user, idle) { user = it }
                SyncField("密码或应用密码", password, idle, secret = true) { password = it }
                SyncField("同步根目录", folder, idle) { folder = it }
                SyncSwitch("Nextcloud 分片上传（5 MiB 起）", options.nextcloud, idle) { options = options.copy(nextcloud = it) }
            }
            Button(enabled = idle, onClick = {
                launchSync {
                    val found = controller.connect(form())
                    cloud = found
                    SyncResult("连接已保存，找到 ${found.names.size} 个云端笔记库")
                }
            }) { Text("保存并查找云端笔记库") }
        }
        if ((if (useS3) s3.endpoint else server).startsWith("http://", true)) {
            Text("HTTP 不加密传输，建议使用 HTTPS。", color = MaterialTheme.colorScheme.error)
        }
        if (options.strategy != Strategy.BOTH) {
            Text("镜像会覆盖目标端，并删除目标端多出的文件。", color = MaterialTheme.colorScheme.error)
        }
        if (!idle) Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp))
            TextButton(onClick = { running?.cancel() }) { Text("取消操作") }
        }
        if (message.isNotEmpty()) Text(message)
        if (active.isEmpty() && vaults.isNotEmpty()) Text("可手动打开笔记库。首次导入后返回首页会自动打开第一个成功导入的库。")
        if (vaults.isNotEmpty()) {
            SettingsSectionTitle("本地笔记库", "预览会保存全局设置，可能创建云端目录。深度校验会下载同名文件。")
            SettingsPageText("默认同步整库，含历史、备注和回收站。隐藏分类仍为明文，云端可见文件名。")
            for (vault in vaults) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(vault.displayName + if (vault.uri == active) "（当前）" else "", Modifier.weight(1f))
                    if (active.isEmpty()) TextButton({ onOpen(vault) }, enabled = idle) { Text("打开") }
                    TextButton({ previewVault(vault.uri) }, enabled = idle) { Text("同步预览") }
                    TextButton({ previewVault(vault.uri, true) }, enabled = idle) { Text("深度校验") }
                }
            }
            OutlinedButton(enabled = idle, onClick = {
                launchSync { SyncResult(controller.syncSelected(active)) }
            }) { Text("同步已配对的库（按已保存设置）") }
        }
        SyncSection("同步规则", options.strategy.label, rulesOpen, { rulesOpen = !rulesOpen }) {
            SettingsPageText("首次配对时，同路径、同大小的文件会下载校验。双向同步遇到内容不同时保留冲突。")
            SyncChoice("方向", options.strategy, Strategy.entries.filter { it != Strategy.NONE }, { it.label }, idle) {
                options = options.copy(strategy = it)
            }
            SyncChoice("冲突处理", options.policy, ConflictPolicy.entries, { it.label }, idle) {
                options = options.copy(policy = it)
            }
            if (options.policy == ConflictPolicy.BOTH) Text("较新版本保留原名，另一份加上 .conflict。时间相同时远端保留原名。副本会使用独立的笔记标识。")
            SyncSwitch("识别文件和目录移动", options.detectMoves, idle) { options = options.copy(detectMoves = it) }
        }
        SyncSection("自动同步", if (options.automatic) "已开启" else "已关闭", scheduleOpen, { scheduleOpen = !scheduleOpen }) {
            SettingsPageText("计划对所有已配对的库生效。更改连接或规则后请重新预览。编辑时只上传已保存文件。冲突、整库清空、批量删除和文件与目录互换需预览。")
            SyncSwitch("启动同步", options.startup, idle) { options = options.copy(startup = it) }
            if (options.startup) SyncField("启动延迟（0–86400 秒）", startupSec, idle) { startupSec = it }
            SyncSwitch("返回前台同步", options.focus, idle) { options = options.copy(focus = it) }
            if (options.focus) SyncField("最小间隔（0–86400 秒）", focusSec, idle) { focusSec = it }
            SyncSwitch("定时同步", options.scheduled, idle) { options = options.copy(scheduled = it) }
            if (options.scheduled) SyncField("同步周期（5–86400 秒）", interval, idle) { interval = it }
            SyncSwitch("实时同步", options.realtime, idle) { options = options.copy(realtime = it) }
            if (options.realtime) {
                SyncField("本地修改后等待（0–86400 秒）", debounceSec, idle) { debounceSec = it }
                SyncSwitch("实时快速同步", options.fast, idle) { options = options.copy(fast = it) }
                if (options.fast) Text("保存时可复用 60 秒内的远端清单，仅用于受版本保护的上传。")
                if (!options.scheduled) {
                    SyncSwitch("前台自动接收其他设备的修改", options.receiveChanges, idle) { options = options.copy(receiveChanges = it) }
                    if (options.receiveChanges) Text("前台空闲时约 5 秒后检查，持续无变化时逐步延长至 5 分钟。会增加网络请求。")
                } else Text("按定时同步周期接收其他设备的修改。")
            }
        }
        SyncSection("传输与日志", "高级设置", transferOpen, { transferOpen = !transferOpen }) {
            SettingsPageText("首次普通上传会用空临时文件检查服务器能否阻止覆盖其他设备的新版本。")
            SyncField("并发数（1–50，默认 8）", concurrency, idle) { concurrency = it }
            SyncField("最小请求间隔（0–60000 毫秒）", requestMs, idle) { requestMs = it }
            SyncSwitch("显示同步状态提示", options.snackbar, idle) { options = options.copy(snackbar = it) }
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级规则" else "高级规则") }
            if (advanced) {
                SyncField("文件上限（MiB，0 不限制）", size, idle) { size = it }
                Text("每行写方向和路径，后面的规则优先。BOTH 双向、LOCAL 本地镜像、REMOTE 远端镜像、NONE 排除。例如 NONE *.tmp 或 BOTH /笔记/**。")
                OutlinedTextField(options.patterns, { options = options.copy(patterns = it) }, Modifier.fillMaxWidth(),
                    enabled = idle, label = { Text("路径规则") }, minLines = 2)
            }
        }
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = idle,
            onClick = {
                launchSync {
                    controller.connect(form())
                    SyncResult("云同步设置已保存")
                }
            },
        ) {
            if (!idle) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text("保存云同步设置")
        }
        if (message.isNotEmpty()) SettingsPageText(message)
        Spacer(Modifier.height(36.dp))
    }
    cloud?.let { found ->
        CloudImportDialog(found, vaults, { cloud = null }, { uri ->
            cloud = null
            previewVault(uri)
        }) { locations ->
            cloud = null
            launchSync {
                try { SyncResult(controller.importVaults(active, found, locations)) }
                finally { onImported() }
            }
        }
    }
    preview?.let { value ->
        val unlocked by controller.foldersUnlocked.collectAsState()
        SyncConfirmation(value.plan, options.policy, unlocked && root == active, { preview = null }) { selected, choices ->
            launchSync {
                controller.run(root, SyncAction.CONFIRM, preview = value, selection = selected, choices = choices, sessionRoot = active)
            }
        }
    }
}

@Composable
private fun SyncSection(
    title: String, summary: String, expanded: Boolean, toggle: () -> Unit, content: @Composable () -> Unit,
) {
    Surface(onClick = toggle, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (expanded) "收起" else "展开")
        }
    }
    if (expanded) content()
}

@Composable
private fun CloudImportDialog(
    cloud: CloudVaults, vaults: List<VaultInfo>, close: () -> Unit, preview: (String) -> Unit,
    download: (Map<String, String>) -> Unit,
) {
    val context = LocalContext.current
    var picking by remember { mutableStateOf("") }
    var locations by remember { mutableStateOf(emptyMap<String, String>()) }
    var error by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
                .onSuccess { locations = locations + (picking to uri.toString()); error = "" }
                .onFailure { error = "请授予文件夹读写权限" }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("云端笔记库（${cloud.names.size}）") },
        text = {
            Column {
                Text(if (cloud.names.isEmpty()) "未发现笔记库。可从本地笔记库生成同步预览并上传。"
                    else "为要下载的库分别选择空文件夹。中断后可重选原位置。下载只补齐同步范围内的文件，不覆盖、不删除，也不切换当前库。")
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(cloud.names) { name ->
                        val local = vaults.firstOrNull { it.displayName.equals(name, true) }
                        val location = locations[name]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(name)
                                if (location != null) Text(Uri.parse(location).lastPathSegment.orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                            if (local != null) {
                                if (local.displayName == name) TextButton({ preview(local.uri) }) { Text("本地已有 · 预览") }
                                else Text("本地重名")
                            } else {
                                if (location != null) TextButton({ locations = locations - name }) { Text("取消") }
                                TextButton({ picking = name; picker.launch(null) }) { Text(if (location == null) "选择位置" else "更改") }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(close) { Text("关闭") } },
        confirmButton = {
            if (cloud.names.isNotEmpty()) TextButton({ download(locations) }, enabled = locations.isNotEmpty()) {
                Text("下载所选（${locations.size}）")
            }
        },
    )
}

@Composable
private fun SyncField(label: String, text: String, enabled: Boolean, secret: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(text, change, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(label) }, visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun SyncSwitch(label: String, value: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change, enabled = enabled)
    }
}

@Composable
private fun <T> SyncChoice(label: String, current: T, values: List<T>, name: (T) -> String, enabled: Boolean, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box {
            OutlinedButton({ open = true }, enabled = enabled) { Text(name(current) + " ▾") }
            DropdownMenu(open, { open = false }) {
                values.forEach { choice ->
                    DropdownMenuItem(text = { Text(name(choice)) }, onClick = { select(choice); open = false })
                }
            }
        }
    }
}

@Composable
private fun SyncConfirmation(plan: SyncPlan, policy: ConflictPolicy, unlocked: Boolean, close: () -> Unit,
    confirm: (Set<SyncTask>, Map<String, ConflictPolicy>) -> Unit) {
    val all = remember(plan) { plan.tasks.toSet() }
    var selected by remember { mutableStateOf(all) }
    var choices by remember { mutableStateOf(emptyMap<String, ConflictPolicy>()) }
    var approved by remember { mutableStateOf(false) }
    val deletes = selected.count { it.removal }
    val unresolved = selected.any { it.op == Operation.CONFLICT && it.key.isRecordFile() &&
        (choices[it.key] ?: policy) == ConflictPolicy.BOTH }
    AlertDialog(
        onDismissRequest = close, title = { Text("同步预览") },
        text = {
            Column {
                Text(plan.summary())
                if (plan.bulkRemoval) Text("检测到批量删除，请核对同步方向和所选文件。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { selected = if (selected == all) emptySet() else all; approved = false }) {
                    Text(if (selected == all) "全不选" else "全选")
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(plan.tasks) { task ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(task in selected, onCheckedChange = { enabled ->
                                val related = all.filter { it.key == task.key }
                                selected = if (enabled) selected + related else selected - related.toSet()
                                approved = false
                            })
                            Column(Modifier.weight(1f)) {
                                Text(task.op.label, color = if (task.removal) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                                val paths = listOfNotNull(task.oldKey, task.key)
                                val label = if (!unlocked && paths.any(FolderLock::contains)) "隐私分类（已锁定）"
                                    else paths.joinToString(" → ") { path ->
                                        // Legacy record names can include a sanitized note path before the hash.
                                        if (!unlocked && path.isRecordFile() && '-' in path.substringAfterLast('/'))
                                            path.substringBeforeLast('/') + "/…" + path.substringAfterLast('-')
                                        else path
                                    }
                                Text(label, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (task.op == Operation.CONFLICT) {
                            SyncChoice("保留", choices[task.key] ?: policy, ConflictPolicy.entries.filter {
                                !task.key.isRecordFile() || it != ConflictPolicy.BOTH
                            }, { it.label }, task in selected) { choices = choices + (task.key to it) }
                        }
                    }
                }
                if (unresolved) Text("历史或备注冲突需选定版本或取消勾选。")
                if (deletes > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(approved, { approved = it })
                    Text("确认删除 $deletes 项", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = { confirm(selected, choices) }, enabled = selected.isNotEmpty() && !unresolved && (deletes == 0 || approved)) {
                Text("确认同步（${selected.size}）")
            }
        },
    )
}
