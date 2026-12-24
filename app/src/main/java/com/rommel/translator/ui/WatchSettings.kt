package com.rommel.translator.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.rommel.translator.AppEvents
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.watch.WatchConfig
import com.rommel.translator.watch.WatchControl
import com.rommel.translator.watch.WatchFolder
import com.rommel.translator.watch.WatchPlanner
import com.rommel.translator.watch.WatchReminder
import com.rommel.translator.watch.WatchRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WatchStatusLink(onClick: () -> Unit) {
    val config by WatchControl.config(LocalContext.current).collectAsState()
    if (!config.enabled) return
    val status by WatchControl.status.collectAsState()
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 40.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(Icons.Outlined.Notifications, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
        Text(status.ifBlank { "正在监听 ${config.folders.size} 个文件夹" }, Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "下载后自动解压", Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun WatchSettings(currentTree: String?, openCleanup: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by WatchControl.config(context).collectAsState()
    val status by WatchControl.status.collectAsState()
    val details by WatchControl.details.collectAsState()
    val resume by AppEvents.resumeTick.collectAsState()
    var notifications by remember(resume) {
        mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = it
    }
    val defaultFolder = FolderPrefs.defaultFolder(context)
    val reminder by WatchReminder.latest.collectAsState()
    var install by remember { mutableStateOf(ExtractionOptions.enabled(context, ExtractionOptions.INSTALL)) }
    var editing by remember(config) { mutableStateOf<WatchFolder?>(null) }
    val deleteSource = SourceCleanup.enabled(context)
    val cleanInstalled = InstallCleanup.enabled(context)
    val cleanupSummary = when {
        deleteSource && cleanInstalled -> "解压后删除原包，安装成功后清理解出的文件"
        deleteSource -> "解压成功后立即删除原包和分卷"
        cleanInstalled -> "安装成功后清理原包、分卷和解出的文件"
        else -> "已关闭，保留原包和解出的文件"
    }
    var confirm by remember(config) { mutableStateOf<WatchConfig?>(null) }
    fun save(next: WatchConfig) {
        val starting = next.enabled && !config.enabled
        WatchControl.save(context, next)
        if (starting && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    fun applyRules(next: WatchConfig) {
        if ((deleteSource || cleanInstalled) && next.needsCleanupConsent(config)) confirm = next else save(next)
    }

    var enableAfterPick by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    fun add(uri: Uri, enable: Boolean) {
        if (adding) return
        adding = true
        scope.launch {
            val folder = withContext(Dispatchers.IO) { persistFolder(context, uri) }
            adding = false
            if (folder == null) {
                Toast.makeText(context, "无法保留读写权限，请重新选择并允许访问该文件夹", Toast.LENGTH_LONG).show()
            } else if (config.folders.any { WatchControl.treeKey(it) == WatchControl.treeKey(folder) }) {
                Toast.makeText(context, "文件夹已在列表中，已更新授权", Toast.LENGTH_SHORT).show()
                if (config.enabled) WatchControl.checkNow(context)
            } else {
                applyRules(config.copy(enabled = config.enabled || enable, folders = config.folders + folder))
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) add(uri, enableAfterPick)
        enableAfterPick = false
    }
    fun pick(enable: Boolean) {
        enableAfterPick = enable
        picker.launch(currentTree?.let(Uri::parse))
    }

    WatchSection {
        OptionSwitch("监听新下载", "每个包独立核对。ZIP、7z 可在稳定 5 秒且结构核对通过后解压，其余通常等待 30 秒。中途开启时，同目录仍有下载会补查近一小时的 ZIP 和 7z，保留原件。", config.enabled) {
            if (it && config.folders.isEmpty()) pick(enable = true)
            else applyRules(config.copy(enabled = it))
        }
        if (config.enabled) {
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(status.ifBlank { "正在启动监听" }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { WatchControl.checkRecent(context) }) { Text("补查近期下载") }
            }
            if (details.isNotEmpty()) {
                Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                    details.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 3.dp))
                    }
                }
            }
            if (reminder.isNotBlank()) {
                Text("最近提醒 · $reminder", style = MaterialTheme.typography.bodySmall,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (vivoPowerSettings) {
                Text(vivoPowerHint, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { openBatterySettings(context) }) { Text("打开后台耗电管理") }
            }
            if (!notifications) {
                TextButton(onClick = {
                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    runCatching { context.startActivity(intent) }.onFailure {
                        Toast.makeText(context, "请在系统设置中允许译盒发送通知", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("开启通知，接收后台解压提醒") }
            }
        }
    }

    WatchSection {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("监听文件夹", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            TextButton(enabled = !adding, onClick = { pick(enable = false) }) { Text("添加文件夹") }
        }
        Text("同组分卷放在同一目录。新下载默认按「空间与清理」处理，点「规则」可单独保留文件。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (folder in config.folders) {
            HorizontalDivider(Modifier.padding(top = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { editing = folder }.padding(vertical = 8.dp)) {
                    Text(folder.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    val summary = buildList {
                        add(if (config.recursive(folder)) "含子目录" else "仅本层")
                        if (folder.rules.notifyOnly) add("仅提醒") else {
                            add(if (config.defaultOutput(folder)) "解压到默认目录" else "原地解压")
                            if (folder.rules.install ?: install) add("安装确认")
                            add(if (folder.rules.allowCleanup) "跟随全局清理" else "安装后也保留文件")
                        }
                    }
                    Text(summary.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { editing = folder }) { Text("规则") }
                TextButton(onClick = {
                    val remaining = config.folders - folder
                    applyRules(config.copy(folders = remaining, enabled = config.enabled && remaining.isNotEmpty()))
                }) { Text("移除") }
            }
        }
        if (currentTree != null && config.folders.none { it.uri == currentTree }) {
            val first = config.folders.isEmpty()
            OutlinedButton(onClick = { add(Uri.parse(currentTree), enable = first) }, enabled = !adding,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(if (first) "直接监听首页当前文件夹" else "添加首页当前文件夹")
            }
        }
    }

    WatchSection {
        Text("默认规则", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 6.dp))
        OptionSwitch(
            "包含子文件夹",
            "最多向下检查 ${WatchPlanner.MAX_DEPTH} 层，跳过隐藏目录和解压结果。",
            config.includeSubfolders
        ) { enabled ->
            val next = config.copy(includeSubfolders = enabled)
            applyRules(next)
        }
        HorizontalDivider()
        OptionSwitch("解压到默认文件夹",
            if (config.useDefault && defaultFolder != null)
                FolderPrefs.defaultFolderName(context).ifBlank { "默认文件夹" }
            else "关闭时，解压结果保存在原包所在的文件夹。",
            config.useDefault
        ) { enabled ->
            if (enabled && defaultFolder == null) {
                Toast.makeText(context, "请先在「文件夹与收藏」设置默认文件夹", Toast.LENGTH_LONG).show()
            } else save(config.copy(useDefault = enabled))
        }
        HorizontalDivider()
        OptionSwitch("解压后打开安装确认", "每个压缩包单独判断。只解出一个 APK 就排队，其他包继续解压。后台点通知依次确认。", install) {
            ExtractionOptions.set(context, ExtractionOptions.INSTALL, it)
            install = it
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = openCleanup).padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("自动清理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(cleanupSummary, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    editing?.let { folder ->
        WatchRuleDialog(folder, config, install, defaultFolder != null, onCancel = { editing = null }) { rules ->
            editing = null
            applyRules(config.copy(folders = config.folders.map { if (it == folder) it.copy(rules = rules) else it }))
        }
    }
    confirm?.let { next ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("允许按全局设置清理？") },
            text = {
                val names = next.folders.filter { it.rules.allowCleanup && !it.rules.notifyOnly }
                    .joinToString("、") { it.name + if (next.recursive(it)) "（含子目录）" else "" }
                val removed = if (next.folders.size < config.folders.size)
                    "移除单独监听的子目录后，仍在父目录监听范围内的新下载会沿用父目录规则。\n\n" else ""
                Text("$removed$names 将沿用「空间与清理」当前和以后的设置。当前$cleanupSummary。可能删除原包、分卷、伪装成图片或视频的压缩包及解出的文件，无法撤销。",
                    modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { confirm = null; save(next) }) { Text("允许清理") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun WatchRuleDialog(
    folder: WatchFolder, config: WatchConfig, install: Boolean, hasDefault: Boolean,
    onCancel: () -> Unit, onSave: (WatchRules) -> Unit
) {
    var rules by remember(folder) { mutableStateOf(folder.rules) }
    val missingDefault = !rules.notifyOnly && (rules.useDefault ?: config.useDefault) && !hasDefault
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(folder.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OptionSwitch("仅提醒", "发现压缩包时点通知打开目录，不解压、不安装、不清理。", rules.notifyOnly) {
                    rules = rules.copy(notifyOnly = it)
                }
                RuleChoice("扫描范围", "仅本层", "含子目录", config.includeSubfolders, rules.includeSubfolders) {
                    rules = rules.copy(includeSubfolders = it)
                }
                if (!rules.notifyOnly) {
                    RuleChoice("解压位置", "原目录", "默认目录", config.useDefault, rules.useDefault) {
                        rules = rules.copy(useDefault = it)
                    }
                    if (missingDefault) Text("请先设置默认文件夹或选择原目录。", color = MaterialTheme.colorScheme.error)
                    RuleChoice("唯一 APK 安装确认", "关闭", "开启", install, rules.install) {
                        rules = rules.copy(install = it)
                    }
                    OptionSwitch("此目录始终保留文件", "开启后即使全局自动清理已打开，也保留原包和解出的文件。", !rules.allowCleanup) {
                        rules = rules.copy(allowCleanup = !it)
                    }
                }
                Text("调整清理设置仅影响新下载，已有文件不会补删。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(enabled = !missingDefault, onClick = { onSave(rules) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } }
    )
}

@Composable
private fun RuleChoice(
    title: String, off: String, on: String, fallback: Boolean, value: Boolean?, change: (Boolean?) -> Unit
) {
    Text("$title · 跟随时为${if (fallback) on else off}", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth().selectableGroup().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (option in listOf(null, false, true)) {
            val selected = option == value
            Surface(Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant) {
                Box(Modifier.selectable(selected, role = Role.RadioButton) { change(option) }.heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center) {
                    Text(when (option) { null -> "跟随"; true -> on; false -> off },
                        style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun WatchSection(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), content = content)
    }
}

/** 目录授权可能与默认目录和收藏共用，移出监听列表时只移除配置。 */
private fun persistFolder(context: Context, uri: Uri): WatchFolder? = runCatching {
    val resolver = context.contentResolver
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    fun granted() = resolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission && it.isWritePermission
    }
    if (!granted()) {
        resolver.takePersistableUriPermission(uri, flags)
        if (!granted()) return null
    }
    val id = DocumentsContract.getTreeDocumentId(uri)
    val name = if (uri.authority == "com.android.externalstorage.documents") {
        id.substringAfter(':').trim('/')
    } else ""
    WatchFolder(uri.toString(), name.ifBlank { SafFileRepository.folderDisplayName(context, uri) })
}.getOrNull()
