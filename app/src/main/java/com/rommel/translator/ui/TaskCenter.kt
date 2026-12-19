package com.rommel.translator.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.ExtractStatus
import com.rommel.translator.service.ExtractService
import com.rommel.translator.service.TaskQueue

@Composable
internal fun TaskCenter(onClose: () -> Unit, onFiles: () -> Unit) {
    val context = LocalContext.current
    val rows by TaskQueue.state.collectAsState()
    val waiting = remember(rows) { rows.count { it.waiting } }
    var cancelId by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    BackHandler(onBack = onClose)

    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column {
            Surface(color = colors.primary) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("← 返回", color = colors.onPrimary) }
                    Text("任务中心", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold)
                    if (rows.isNotEmpty()) {
                        TextButton(onClick = onFiles) { Text("添加任务", color = colors.onPrimary) }
                    }
                }
            }
            if (rows.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                    Text("还没有解压任务", style = MaterialTheme.typography.titleMedium)
                    Text("在文件页点「解压」，或多选压缩包批量解压。", color = colors.onSurfaceVariant)
                    Button(onClick = onFiles) { Text("去文件页") }
                }
                return@Column
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("在文件页点「解压」或多选压缩包，可追加任务。",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                itemsIndexed(rows, key = { _, task -> task.id }) { index, task ->
                    val previous = rows.getOrNull(index - 1)
                    val next = rows.getOrNull(index + 1)
                    val heading = when {
                        task.running -> "当前任务"
                        task.waiting && previous?.waiting != true -> "等待解压 · $waiting"
                        !task.waiting && (previous == null || previous.running || previous.waiting) -> "最近任务"
                        else -> null
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (heading != null) Text(heading, style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold, color = colors.primary)
                        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(task.name, style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                if (task.canControl) {
                                    CurrentTaskActions { cancelId = task.id }
                                } else {
                                    Text(task.status, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                }
                                if (task.waiting) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(onClick = { TaskQueue.move(context, task.id, -1) },
                                            enabled = previous?.waiting == true) {
                                            Icon(Icons.Outlined.KeyboardArrowUp, "上移 ${task.name}")
                                        }
                                        IconButton(onClick = { TaskQueue.move(context, task.id, 1) },
                                            enabled = next?.waiting == true) {
                                            Icon(Icons.Outlined.KeyboardArrowDown, "下移 ${task.name}")
                                        }
                                        Spacer(Modifier.weight(1f))
                                        TextButton(onClick = { cancelId = task.id }) { Text("取消排队", color = colors.error) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // 队列随时可能前进。确认时只操作原任务，已结束的任务不再提供取消入口。
    cancelId?.let { id ->
        val task = rows.firstOrNull { it.id == id && (it.canControl || it.waiting) } ?: return@let
        AlertDialog(
            onDismissRequest = { cancelId = null },
            title = { Text(if (task.running) "取消当前解压？" else "取消排队？") },
            text = { Text(task.name, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = {
                    cancelId = null
                    TaskQueue.cancel(context, id)
                }) { Text("确认取消", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { cancelId = null }) { Text("保留任务") } }
        )
    }
}

@Composable
private fun CurrentTaskActions(onCancel: () -> Unit) {
    val context = LocalContext.current
    val status by ExtractStatus.state.collectAsState()
    if (status.running) {
        Text(if (status.paused) "已暂停" else status.stage, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        LinearProgressIndicator(progress = { status.percent / 100f }, modifier = Modifier.fillMaxWidth())
        val detail = listOf("${status.percent}%", status.transferText.takeUnless { status.paused }.orEmpty(),
            status.currentFile.takeUnless { it == status.archiveName }.orEmpty())
            .filter(String::isNotBlank).joinToString(" · ")
        Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { ExtractService.togglePause(context) }, enabled = status.canControl,
            modifier = Modifier.weight(1f)) {
            Text(if (status.paused) "继续解压" else "暂停解压")
        }
        TextButton(onClick = onCancel, enabled = status.canControl) { Text("取消当前", color = MaterialTheme.colorScheme.error) }
    }
}
