package com.kangle.kardleaf.ui

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.kangle.kardleaf.data.sync.SyncLog
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay

@Composable
internal fun SyncSnackbar(modifier: Modifier = Modifier) {
    val notice by SyncLog.notice.collectAsState()
    var showLog by remember { mutableStateOf(false) }
    notice?.let { current ->
        LaunchedEffect(current) {
            if (!current.running) {
                delay(4500)
                SyncLog.dismiss(current)
            }
        }
        Surface(
            onClick = { showLog = true },
            modifier = modifier.navigationBarsPadding().padding(bottom = 104.dp),
            shape = CircleShape,
            color = Color(0xFFF1F5FC),
            contentColor = Color(0xFF24364C),
            shadowElevation = 3.dp,
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (current.running) CircularProgressIndicator(
                    Modifier.size(16.dp), color = Color(0xFF426293), strokeWidth = 2.dp,
                )
                Text(current.status, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
        }
    }
    if (showLog) SyncLogDialog { showLog = false }
}

@Composable
internal fun SyncLogDialog(close: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var detailed by remember { mutableStateOf(false) }
    var history by remember(detailed) { mutableStateOf(SyncLog.snapshot(detailed)) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(detailed) {
        while (true) {
            delay(500)
            history = SyncLog.snapshot(detailed)
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (detailed) "详细日志" else "同步日志", Modifier.weight(1f))
                TextButton(onClick = { detailed = !detailed; copied = false }) {
                    Text(if (detailed) "简约日志" else "详细日志 · AI")
                }
            }
        },
        text = {
            key(detailed) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (history.isEmpty()) item { Text("暂无日志") }
                    items(history) { line -> SelectionContainer { Text(line, style = MaterialTheme.typography.bodySmall) } }
                }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(SyncLog.snapshot(detailed).asReversed().joinToString("\n")))
                    copied = true
                }, enabled = history.isNotEmpty()) { Text(if (copied) "已复制" else "复制全部") }
                TextButton(onClick = { SyncLog.clear(); history = emptyList(); copied = false }) { Text("清空日志") }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } },
    )
}
