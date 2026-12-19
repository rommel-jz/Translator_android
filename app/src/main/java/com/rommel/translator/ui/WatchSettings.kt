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
import androidx.compose.foundation.shape.RoundedCornerShape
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
    val resume by AppEvents.resumeTick.collectAsState()
    var notifications by remember(resume) {
        mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = it
    }
    val defaultFolder = FolderPrefs.defaultFolder(context)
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
    fun enableOrAdd(next: WatchConfig) {
        // 新授权的文件夹也会沿用全局清理选项，先让用户看清删除范围。
        if (next.enabled && (deleteSource || cleanInstalled)) confirm = next else save(next)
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
                enableOrAdd(config.copy(enabled = config.enabled || enable, folders = config.folders + folder))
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
        OptionSwitch("监听新下载", "后台监听会显示常驻通知。仅处理新增或更新的压缩包，文件稳定 30 秒后再解压。", config.enabled) {
            if (it && config.folders.isEmpty()) pick(enable = true)
            else enableOrAdd(config.copy(enabled = it))
        }
        if (config.enabled) {
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(status.ifBlank { "正在启动监听" }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { WatchControl.checkNow(context) }) { Text("立即检查") }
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
        Text("请选择实际下载目录，例如 QuarkDownloads。同组分卷请放在同一个文件夹。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (folder in config.folders) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(folder.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = {
                    val remaining = config.folders - folder
                    save(config.copy(folders = remaining, enabled = config.enabled && remaining.isNotEmpty()))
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
        OptionSwitch(
            "包含子文件夹",
            "最多向下检查 ${WatchPlanner.MAX_DEPTH} 层，跳过隐藏目录和解压结果。首次开启会跳过已有文件，自动清理也会应用到子文件夹。",
            config.includeSubfolders
        ) { enabled ->
            val next = config.copy(includeSubfolders = enabled)
            if (enabled) enableOrAdd(next) else save(next)
        }
    }

    WatchSection {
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
        var install by remember { mutableStateOf(ExtractionOptions.enabled(context, ExtractionOptions.INSTALL)) }
        OptionSwitch("解压后打开安装确认", "与设置首页共用。只解出一个 APK 时生效，后台完成后点通知继续。", install) {
            ExtractionOptions.set(context, ExtractionOptions.INSTALL, it)
            install = it
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = openCleanup).padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("自动清理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(cleanupSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    confirm?.let { next ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("监听文件夹也会自动清理") },
            text = {
                val scopeName = if (next.includeSubfolders) "监听目录及其子文件夹" else "监听目录"
                Text("${scopeName}将按「空间与清理」的设置，$cleanupSummary。原包包括识别为压缩包的图片、视频和文档，删除后无法撤销。")
            },
            confirmButton = { TextButton(onClick = { confirm = null; save(next) }) { Text("继续监听") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } }
        )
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
