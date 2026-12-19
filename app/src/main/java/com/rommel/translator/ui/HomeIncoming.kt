package com.rommel.translator.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.VolumeResolver

/** 分享多组文件时，单包选择和分卷详情在按需加载的列表中查看。 */
@Composable
internal fun HomeIncoming(
    groups: List<ArchiveFile>,
    targetName: String?,
    running: Boolean,
    saving: Boolean,
    automatic: Boolean,
    onAutoChange: (Boolean) -> Unit,
    onExtract: (List<ArchiveFile>) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val single = groups.singleOrNull()
    val ready = remember(groups) {
        groups.filter { group ->
            group.volumeIssue == null && group.volumes.all { VolumeResolver.isArchiveName(it.name) }
        }
    }
    val batch = ready.size > 1
    val enabled = !running && !saving && targetName != null
    var choosing by remember(groups) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surface, shadowElevation = 1.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        single == null -> "收到 ${groups.size} 组文件"
                        single.isMultiVolume -> "收到 ${single.volumeCount} 个分卷"
                        else -> "收到文件"
                    },
                    modifier = Modifier.weight(1f),
                    color = colors.primary, style = MaterialTheme.typography.labelLarge
                )
                IconButton(onClick = onDismiss, enabled = !saving) {
                    Icon(Icons.Outlined.Close, "关闭收到的文件")
                }
            }
            Text(
                single?.name ?: groups.take(2).joinToString("、") { it.name } + if (groups.size > 2) " 等" else "",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            Text(
                when {
                    targetName == null -> "请先选择文件夹"
                    single?.volumeIssue != null -> single.volumeIssue
                    single?.format == ArchiveFormat.UNKNOWN -> "将按内容识别并解压到 $targetName"
                    else -> "解压到 $targetName"
                },
                color = if (single?.volumeIssue != null) colors.error else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    onClick = {
                        when {
                            single != null -> onExtract(groups)
                            batch -> onExtract(ready)
                            else -> choosing = true
                        }
                    },
                    enabled = enabled && single?.volumeIssue == null
                ) {
                    Text(when {
                        single != null -> "开始解压"
                        batch -> "解压已识别的 ${ready.size} 个包"
                        else -> "选择文件解压"
                    })
                }
                TextButton(onClick = onSave, enabled = enabled) {
                    Text(if (saving) "保存中…" else "保存原文件")
                }
            }
            if (batch) {
                TextButton(onClick = { choosing = true }, enabled = enabled) { Text("单独选择文件") }
            }
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
            OptionSwitch("从其他应用打开时自动解压", "下次将单个压缩包或同组分卷解压到默认文件夹", automatic, onAutoChange)
        }
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("选择文件解压") },
            text = {
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(groups) { group ->
                        TextButton(
                            onClick = { choosing = false; onExtract(listOf(group)) },
                            enabled = enabled && group.volumeIssue == null
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(group.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val detail = when {
                                    group.isMultiVolume -> "共 ${group.volumeCount} 卷"
                                    group.format == ArchiveFormat.UNKNOWN -> "按内容识别"
                                    else -> group.format.label
                                }
                                Text(group.volumeIssue ?: detail, style = MaterialTheme.typography.bodySmall,
                                    color = if (group.volumeIssue == null) colors.onSurfaceVariant else colors.error)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text("取消") } }
        )
    }
}
