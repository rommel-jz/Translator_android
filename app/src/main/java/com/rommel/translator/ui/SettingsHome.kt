package com.rommel.translator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.watch.WatchControl

internal enum class SettingsPage(val title: String, val icon: ImageVector) {
    FOLDERS("文件夹与收藏", Icons.Outlined.Star),
    WATCH("下载后自动解压", Icons.Outlined.Search),
    CLEANUP("空间与清理", Icons.Outlined.Delete),
    PASSWORDS("密码本", Icons.Outlined.Lock),
    OPENING("打开与接收", Icons.Outlined.Share),
    BACKGROUND("后台与悬浮窗", Icons.Outlined.Notifications),
    ABOUT("关于与更新", Icons.Outlined.Info)
}

@Composable
internal fun SettingsHome(
    folder: String, passwords: Int, overlay: Boolean, automaticCleanup: Boolean,
    incoming: Boolean, version: String, onOpen: (SettingsPage) -> Unit
) {
    val context = LocalContext.current
    val watch by WatchControl.config(context).collectAsState()
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surface) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            for (key in listOf(ExtractionOptions.INSTALL, ExtractionOptions.NESTED)) {
                val install = key == ExtractionOptions.INSTALL
                var enabled by remember(key) { mutableStateOf(ExtractionOptions.enabled(context, key)) }
                OptionSwitch(
                    if (install) "解压后打开安装确认" else "继续解压内层压缩包",
                    if (install) "监听时每包只有一个 APK 就排队，逐个确认安装" else "最多再解两层，保留内层原包",
                    enabled
                ) {
                    ExtractionOptions.set(context, key, it)
                    enabled = it
                }
            }
        }
    }
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surface) {
        Column {
            for (page in SettingsPage.entries) {
                val summary = when (page) {
                    SettingsPage.FOLDERS -> folder.ifBlank { "未设置" }
                    SettingsPage.WATCH -> if (watch.enabled) "已开启 · ${watch.folders.size} 个文件夹" else "选择要监听的文件夹"
                    SettingsPage.CLEANUP -> if (automaticCleanup) "自动清理已开启" else "自动清理已关闭"
                    SettingsPage.PASSWORDS -> "$passwords 条"
                    SettingsPage.OPENING -> if (incoming) "外部分享时自动解压" else "从其他应用打开或分享"
                    SettingsPage.BACKGROUND -> if (overlay) "悬浮窗已开" else "悬浮窗已关"
                    SettingsPage.ABOUT -> version
                }
                if (page != SettingsPage.FOLDERS) {
                    HorizontalDivider(Modifier.padding(start = 62.dp), color = colors.outlineVariant.copy(alpha = 0.45f))
                }
                Row(
                    Modifier.fillMaxWidth().clickable { onOpen(page) }.heightIn(min = 58.dp)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Box(Modifier.size(34.dp).background(colors.primaryContainer, RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(page.icon, null, Modifier.size(20.dp), tint = colors.onPrimaryContainer)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(page.title, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyLarge)
                        Text(summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.outline)
                }
            }
        }
    }
}

@Composable
internal fun OptionSwitch(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
