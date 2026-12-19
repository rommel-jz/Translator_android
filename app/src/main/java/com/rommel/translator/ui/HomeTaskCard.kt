package com.rommel.translator.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.ExtractState
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.service.ExtractService

/** 进行中突出进度，完成后保留一个主操作。 */
@Composable
internal fun HomeTaskCard(
    status: ExtractState,
    sharing: Boolean,
    onInstall: (Uri) -> Unit,
    onOpen: (() -> Unit)?,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surface,
        shadowElevation = 1.dp
    ) {
        Column(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (status.running) {
                RunningTask(status)
                return@Column
            }
            val hasApk = status.apks.isNotEmpty()
            val single = status.apks.singleOrNull()?.takeIf { status.apkCount == 1 }
            val hasOutput = onOpen != null
            val success = status.done && status.error == null
            val tint = when {
                status.error != null -> colors.error
                !success -> colors.onSurfaceVariant
                colors.surface.luminance() > 0.5f -> colors.onSecondaryContainer
                else -> colors.secondary
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    when {
                        status.error != null -> Icons.Outlined.Warning
                        success -> Icons.Outlined.CheckCircle
                        else -> Icons.Outlined.Info
                    },
                    null, Modifier.size(20.dp), tint = tint
                )
                Text(
                    status.stage, Modifier.weight(1f), color = tint,
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold
                )
                if (hasOutput || status.foundPassword != null) {
                    ResultMenu(status, hasOutput, sharing, onShare, onDelete, onDismiss)
                } else {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Outlined.Close, "收起任务", tint = colors.onSurfaceVariant)
                    }
                }
            }
            val title = when {
                hasApk -> "找到 ${status.apkCount} 个安装包"
                hasOutput -> status.outputFolderName
                else -> status.archiveName
            }
            if (single != null) {
                ApkSummary(single)
            } else if (title.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (hasApk) {
                        Box(
                            Modifier.background(colors.primaryContainer, RoundedCornerShape(12.dp))
                                .sizeIn(minWidth = 46.dp, minHeight = 46.dp).padding(6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("APK", style = MaterialTheme.typography.labelMedium,
                                color = colors.onPrimaryContainer, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val subtitle = when {
                            hasApk -> status.outputFolderName
                            hasOutput -> status.archiveName
                            else -> ""
                        }
                        if (subtitle.isNotBlank() && subtitle != title) {
                            Text(subtitle, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            status.error?.let { error ->
                Text(error.removePrefix("解压失败："), style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant)
            }
            if (status.batchSummary.isNotEmpty()) {
                Text(status.batchSummary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            RetryActions(status)
            if (sharing) Text("正在准备分享文件…", style = MaterialTheme.typography.bodySmall, color = colors.primary)
            if (hasApk) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ExtractedApkActions(status, onInstall, modifier = Modifier.weight(1f), compact = true)
                    if (onOpen != null) TextButton(onClick = onOpen) { Text("查看文件") }
                }
            } else if (onOpen != null) {
                Button(onClick = onOpen, shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("打开解压结果", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun RunningTask(status: ExtractState) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val stage = if (status.batchTotal > 1) "${status.batchIndex}/${status.batchTotal} · ${status.stage}" else status.stage
        Text(stage, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("${status.percent}%", color = colors.primary, style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold)
    }
    LinearProgressIndicator(
        progress = { status.percent / 100f },
        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp))
    )
    if (status.transferText.isNotBlank() && !status.paused) {
        Text(status.transferText, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    Column {
        if (status.archiveName.isNotBlank()) {
            Text(status.archiveName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
        if (status.currentFile.isNotBlank() && status.currentFile != status.archiveName) {
            Text(status.currentFile, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilledTonalButton(onClick = { ExtractService.togglePause(context) }, enabled = status.canControl,
            modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
            Text(if (status.paused) "继续解压" else "暂停解压")
        }
        TextButton(onClick = { ExtractService.cancel(context) }, enabled = status.canControl) {
            Text(if (status.batchTotal > 1) "取消队列" else "取消解压", color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ResultMenu(
    status: ExtractState,
    hasOutput: Boolean,
    sharing: Boolean,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var expanded by remember(status.outputUri) { mutableStateOf(false) }
    var showPassword by remember(status.outputUri) { mutableStateOf(false) }
    val installing by ApkSession.busy.collectAsState()
    val cleaning by ManualCleanup.active.collectAsState()
    val ready = !sharing && !installing && !cleaning
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Outlined.MoreVert, "更多操作", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (hasOutput) {
                DropdownMenuItem(
                    text = { Text("分享解压结果") },
                    leadingIcon = { Icon(Icons.Outlined.Share, null) },
                    enabled = ready,
                    onClick = { expanded = false; onShare() }
                )
            }
            if (status.foundPassword != null) {
                DropdownMenuItem(
                    text = { Text("查看本次使用的密码") },
                    leadingIcon = { Icon(Icons.Outlined.Lock, null) },
                    onClick = { expanded = false; showPassword = true }
                )
            }
            if (hasOutput && status.sourceDeletePlan != null) {
                DropdownMenuItem(
                    text = { Text("删除原压缩包", color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error) },
                    enabled = ready,
                    onClick = { expanded = false; onDelete() }
                )
            }
            DropdownMenuItem(
                text = { Text("收起任务") },
                leadingIcon = { Icon(Icons.Outlined.Close, null) },
                enabled = !sharing,
                onClick = { expanded = false; onDismiss() }
            )
        }
    }
    if (showPassword) {
        AlertDialog(
            onDismissRequest = { showPassword = false },
            title = { Text("本次解压使用的密码") },
            text = { Text(status.foundPassword.orEmpty()) },
            confirmButton = { TextButton(onClick = { showPassword = false }) { Text("关闭") } }
        )
    }
}
