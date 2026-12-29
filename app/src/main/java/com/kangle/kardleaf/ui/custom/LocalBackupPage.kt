package com.kangle.kardleaf.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kangle.kardleaf.data.repository.DevicePreview
import com.kangle.kardleaf.data.repository.DeviceSettings
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.sync.VaultExportProgress
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LocalBackupPage(prefs: PrefsManager, onImport: (Uri) -> Unit, export: () -> Unit, auto: () -> Unit) {
    val context = LocalContext.current
    var source by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { source = it }
    val days = prefs.getAutoBackupIntervalDays()
    SettingsListGroup {
        SettingsActionRow(Icons.Outlined.FileDownload, "导入数据", "打开笔记库文件夹，可选设备配置", { picker.launch(null) })
        SettingsActionRow(Icons.Outlined.FileUpload, "导出数据", "复制整个笔记库到新文件夹", export)
        SettingsActionRow(Icons.Outlined.Schedule, "自动备份", when {
            days == 0 -> "已关闭"
            prefs.getAutoBackupDirUri() == null -> "请选择备份目录"
            else -> "每 $days 天"
        }, auto)
    }
    SettingsPageText("包含笔记、附件、历史、备注和回收站。已加密文件保持原样，隐藏分类仍为明文。请保存到库外的安全目录。")
    val uri = source ?: return
    var choices by remember(uri) { mutableStateOf<List<DevicePreview>?>(null) }
    var selected by remember(uri) { mutableStateOf<DevicePreview?>(null) }
    LaunchedEffect(uri) {
        try {
            choices = withContext(Dispatchers.IO) { DeviceSettings(prefs).previews(context, uri) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Toast.makeText(context, "无法读取笔记库，请检查文件夹和读写权限", Toast.LENGTH_LONG).show()
            source = null
        }
    }
    AlertDialog(
        onDismissRequest = { source = null },
        title = { Text("导入笔记库") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("将直接打开所选文件夹，后续修改会写入该目录。原笔记库保留。")
                when {
                    choices == null -> Text("正在读取设备配置…")
                    choices.isNullOrEmpty() -> Text("未找到可用配置，保留本机设置。")
                    else -> {
                        Text("应用配置", style = MaterialTheme.typography.titleSmall)
                        for (item in listOf(null) + choices.orEmpty()) {
                            Row(Modifier.fillMaxWidth().clickable { selected = item }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected == item, onClick = null)
                                Column(Modifier.padding(start = 12.dp)) {
                                    Text(item?.device ?: "不导入配置")
                                    if (item != null) Text(item.filename, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        selected?.let {
                            Text(if (it.changes.isEmpty()) "与本机设置一致" else
                                "将更改 ${it.changes.size} 项 · " + it.changes.keys.joinToString("、"),
                                color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = { source = null }) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = choices != null, onClick = {
                try {
                    context.contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: SecurityException) {
                    Toast.makeText(context, "无法保留文件夹授权，请重新选择", Toast.LENGTH_LONG).show()
                    return@TextButton
                }
                selected?.changes?.values?.forEach { it() }
                source = null
                onImport(uri)
            }) { Text("确认导入") }
        },
    )
}

@Composable
internal fun VaultExportDialog(state: StateFlow<VaultExportProgress?>, cancel: () -> Unit) {
    val progress = state.collectAsState().value ?: return
    var cancelling by remember { mutableStateOf(false) }
    val finishing = progress.completed == progress.total
    AlertDialog(
        onDismissRequest = {},
        title = { Text("导出笔记库") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (cancelling || progress.total == null || finishing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(when {
                        cancelling -> "正在取消并清理临时文件…"
                        finishing -> "正在完成导出…"
                        else -> "正在统计文件…"
                    })
                } else {
                    LinearProgressIndicator(progress = progress.fraction, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("已复制 ${progress.completed} / ${progress.total} 个文件")
                        Text("${(progress.fraction * 100).toInt()}%")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !cancelling && !finishing, onClick = { cancelling = true; cancel() }) {
                Text("取消导出")
            }
        },
    )
}
