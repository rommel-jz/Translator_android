package com.rommel.translator.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.prefs.RecentExtract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun HomeFolderBar(
    name: String,
    isDefault: Boolean,
    loading: Boolean,
    empty: Boolean,
    enabled: Boolean,
    onBrowse: () -> Unit,
    onChange: () -> Unit,
    onWatch: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                        .clickable(enabled, onClickLabel = "浏览文件夹", role = Role.Button, onClick = onBrowse)
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(38.dp).background(colors.primaryContainer, RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (loading) {
                            CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp)
                        } else {
                            Canvas(Modifier.size(22.dp)) {
                                val radius = CornerRadius(2.dp.toPx())
                                drawRoundRect(colors.primary, Offset(0f, size.height * 0.12f),
                                    Size(size.width * 0.5f, size.height * 0.48f), radius)
                                drawRoundRect(colors.primary, Offset(0f, size.height * 0.25f),
                                    Size(size.width, size.height * 0.63f), radius)
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            name.trimEnd('/').substringAfterLast('/').ifBlank { "当前文件夹" },
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            when {
                                loading -> "正在扫描…"
                                empty -> "暂无压缩包"
                                isDefault -> "默认文件夹"
                                else -> "当前文件夹"
                            },
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                        )
                    }
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp),
                        tint = colors.onSurfaceVariant)
                }
                TextButton(onClick = onChange, enabled = enabled) { Text("更换") }
            }
            WatchStatusLink(onClick = onWatch)
        }
    }
}

@Composable
internal fun HomeArchiveItem(
    archive: ArchiveFile,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onWatch: () -> Unit,
    options: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = if (selected) androidx.compose.foundation.BorderStroke(1.dp, colors.primary) else null
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button,
                    onClickLabel = if (selected) "收起解压选项" else "展开解压选项", onClick = onSelect)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val accent = if (colors.surface.luminance() < 0.5f) colors.primary else when (archive.format) {
                    ArchiveFormat.ZIP -> Color(0xFF97500D)
                    ArchiveFormat.SEVEN_Z -> Color(0xFF006859)
                    ArchiveFormat.RAR -> Color(0xFF6438B5)
                    ArchiveFormat.UNKNOWN -> colors.onSurfaceVariant
                    else -> colors.primary
                }
                Box(
                    Modifier.background(accent.copy(alpha = 0.11f), RoundedCornerShape(11.dp))
                        .sizeIn(minWidth = 44.dp, minHeight = 44.dp).padding(5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (archive.format == ArchiveFormat.UNKNOWN) "包" else archive.format.label,
                        style = MaterialTheme.typography.labelMedium, color = accent, fontWeight = FontWeight.Bold)
                }
                Column(Modifier.weight(1f)) {
                    Text(archive.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val meta = if (archive.isMultiVolume) "${formatSize(archive.size)} · ${archive.volumeCount} 卷"
                        else formatSize(archive.size)
                    Text(archive.volumeIssue ?: meta, style = MaterialTheme.typography.bodySmall,
                        color = if (archive.volumeIssue == null) colors.onSurfaceVariant else colors.error)
                }
                if (archive.volumeIssue != null) {
                    Icon(Icons.Outlined.Warning, null, Modifier.size(20.dp), tint = colors.error)
                } else {
                    Icon(if (selected) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        null, Modifier.size(20.dp), tint = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
            if (archive.volumeIssue?.startsWith("缺少分卷") == true) {
                TextButton(onClick = onWatch, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text("设置监听，补齐后自动解压")
                }
            }
            if (selected && archive.volumeIssue == null) options()
        }
    }
}

@Composable
internal fun HomeRecent(items: List<RecentExtract>, onOpen: (RecentExtract) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }
    val time = remember { SimpleDateFormat("MM/dd HH:mm", Locale.CHINA) }
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
            Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("最近解压", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold)
                if (items.size > 2) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起" else "全部 ${items.size} 条")
                    }
                }
            }
            val visible = if (expanded) items else items.take(2)
            visible.forEach { item ->
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "打开解压结果") { onOpen(item) }
                        .heightIn(min = 52.dp).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.outputTitle, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        if (item.timestamp > 0) {
                            Text(time.format(Date(item.timestamp)), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp),
                        tint = colors.onSurfaceVariant)
                }
            }
        }
    }
}
