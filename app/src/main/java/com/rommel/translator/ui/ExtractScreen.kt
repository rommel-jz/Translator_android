package com.rommel.translator.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.rommel.translator.AppEvents
import com.rommel.translator.ExtractStatus
import com.rommel.translator.IncomingBatch
import com.rommel.translator.IncomingFileBus
import com.rommel.translator.UiCommand
import com.rommel.translator.UiCommandBus
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchivePreview
import com.rommel.translator.archive.ArchivePreviewLoader
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
import com.rommel.translator.prefs.RecentExtract
import com.rommel.translator.prefs.RecentExtractStore
import com.rommel.translator.service.ExtractService
import com.rommel.translator.update.UpdateInfo
import com.rommel.translator.update.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private val HeaderStart = Color(0xFF6A5CFF)
private val HeaderEnd = Color(0xFF4E8CFF)

// 底部导航页索引：首页 / 文件 / 设置
private const val TAB_HOME = 0
private const val TAB_FILES = 1
private const val TAB_SETTINGS = 2

@Composable
fun ExtractScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by ExtractStatus.state.collectAsState()
    val incomingFile by IncomingFileBus.incoming.collectAsState()
    val resumeTick by AppEvents.resumeTick.collectAsState()
    val uiCommand by UiCommandBus.command.collectAsState()

    var treeUriString by rememberSaveable {
        mutableStateOf(FolderPrefs.defaultFolder(context) ?: FolderPrefs.lastFolder(context))
    }
    var defaultFolderUri by remember { mutableStateOf(FolderPrefs.defaultFolder(context)) }
    var bookmarks by remember { mutableStateOf(FolderPrefs.bookmarks(context)) }
    var overlayEnabled by remember {
        mutableStateOf(
            context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
                .getBoolean("overlay_enabled", false)
        )
    }
    var folderName by remember { mutableStateOf("") }
    var archives by remember { mutableStateOf<List<ArchiveFile>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<ArchiveFile?>(null) }
    var password by remember { mutableStateOf("") }
    var useDefaultFolderForOutput by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var browserTarget by remember { mutableStateOf<BrowserTarget?>(null) }
    // 底部导航：0 首页（解压）、1 设置、2 文件
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var autoExtractIncoming by remember {
        mutableStateOf(
            context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
                .getBoolean("auto_extract_incoming", false)
        )
    }
    var savingIncoming by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewInfo by remember { mutableStateOf<ArchivePreview?>(null) }
    var previewArchiveName by remember { mutableStateOf("") }
    var deleteConfirm by remember { mutableStateOf(false) }
    var sharingResult by remember { mutableStateOf(false) }
    var recentList by remember { mutableStateOf(RecentExtractStore.list(context)) }
    var vaultEntries by remember { mutableStateOf(PasswordVault.entries(context)) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var updateMessage by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var downloadPercent by remember { mutableStateOf(0) }
    var downloadBytes by remember { mutableStateOf(0L) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }

    var cleanupEnabled by remember { mutableStateOf(InstallCleanup.enabled(context)) }
    var confirmCleanup by rememberSaveable { mutableStateOf(false) }
    var deleteSources by remember { mutableStateOf(SourceCleanup.enabled(context)) }
    var confirmDeleteSources by rememberSaveable { mutableStateOf(false) }
    val installApk = rememberApkInstaller {
        browserTarget = null
        selectedTab = TAB_HOME
        refreshKey++
    }

    fun installUpdate(file: File) {
        try {
            installApk(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file))
        } catch (e: IllegalArgumentException) {
            updateError = "无法读取更新包：${e.message}"
        }
    }

    fun startDownload(info: UpdateInfo) {
        if (downloading) return
        if (!UpdateManager.isNetworkAvailable(context)) {
            updateError = "当前没有网络连接"
            return
        }
        downloading = true
        downloadPercent = 0
        downloadBytes = 0
        updateError = null
        updateMessage = "正在下载 v${info.versionName}…"
        scope.launch {
            val res = runCatching {
                UpdateManager.downloadApk(context, info) { pct, bytes ->
                    mainHandler.post {
                        if (pct >= 0) downloadPercent = pct
                        downloadBytes = bytes
                    }
                }
            }
            downloading = false
            res.onSuccess { file ->
                downloadedApk = file
                updateMessage = "v${info.versionName} 下载完成，请在系统安装器中确认"
                installUpdate(file)
            }.onFailure { e ->
                updateMessage = null
                updateError = "更新下载失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    fun checkUpdate(manual: Boolean) {
        if (updateChecking || downloading) return
        if (!UpdateManager.isNetworkAvailable(context)) {
            if (manual) updateError = "当前没有网络连接"
            return
        }
        updateChecking = true
        updateError = null
        updateMessage = null
        scope.launch {
            val res = runCatching { UpdateManager.checkForUpdate(context) }
            updateChecking = false
            res.onSuccess { info ->
                if (info == null) {
                    if (manual) updateMessage = "当前已是最新版本"
                } else {
                    updateInfo = info
                    updateError = null
                    // 发现新版本后自动下载并调起安装
                    startDownload(info)
                }
            }.onFailure { e ->
                if (manual) updateError = "检查更新失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            FolderPrefs.setLastFolder(context, uri.toString())
            if (FolderPrefs.defaultFolder(context) == null) {
                val dn = runCatching {
                    SafFileRepository.folderDisplayName(context, uri)
                }.getOrDefault("我的文件夹")
                FolderPrefs.setDefaultFolder(context, uri.toString(), dn)
                defaultFolderUri = uri.toString()
            }
            treeUriString = uri.toString()
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun startIncomingExtraction(archive: ArchiveFile, targetTree: String) {
        if (archive.volumeIssue != null) return
        ensureNotifPermission()
        ExtractStatus.reset()
        ExtractService.start(
            context,
            ExtractRequest(
                archiveName = archive.name,
                format = archive.format,
                volumeUris = archive.volumes.map { it.uri }.ifEmpty { listOf(archive.uri) },
                password = PasswordVault.passwordFor(context, archive.name),
                outputTreeUri = Uri.parse(targetTree),
                outputFolderName = VolumeResolver.baseName(archive.name) + "_extracted"
            )
        )
        IncomingFileBus.clear()
    }

    fun saveIncomingFiles(batch: IncomingBatch, targetTree: String) {
        if (savingIncoming) return
        savingIncoming = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val tree = DocumentFile.fromTreeUri(context, Uri.parse(targetTree))
                        ?: throw IllegalStateException("无法访问保存位置")
                    batch.files.forEach { f ->
                        val existing = tree.findFile(f.name)?.takeIf { it.isFile }
                        val doc = existing ?: tree.createFile("application/octet-stream", f.name)
                            ?: throw IllegalStateException("无法创建文件：${f.name}")
                        context.contentResolver.openInputStream(f.uri)?.use { ins ->
                            context.contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                                ins.copyTo(out)
                            } ?: throw IllegalStateException("无法写入文件：${f.name}")
                        } ?: throw IllegalStateException("无法读取文件：${f.name}")
                    }
                }
            }
            savingIncoming = false
            res.onSuccess {
                val name = FolderPrefs.defaultFolderName(context).ifBlank {
                    folderName.ifBlank { "我的文件夹" }
                }
                message = "已保存到：$name"
                IncomingFileBus.clear()
                refreshKey++
            }.onFailure { e ->
                message = "保存失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    // 开启“收到后自动解压”时：收到单个压缩包（或同一组分卷）直接解压到默认文件夹
    LaunchedEffect(incomingFile) {
        val batch = incomingFile ?: return@LaunchedEffect
        val auto = context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
            .getBoolean("auto_extract_incoming", false)
        if (!auto || status.running) return@LaunchedEffect
        val targetTree = FolderPrefs.defaultFolder(context) ?: treeUriString ?: return@LaunchedEffect
        val groups = archiveGroupsOf(batch)
        if (groups.size != 1) return@LaunchedEffect
        startIncomingExtraction(groups.first(), targetTree)
    }

    LaunchedEffect(status.done) {
        if (status.done) refreshKey++
    }

    LaunchedEffect(treeUriString, refreshKey, resumeTick, selectedTab, browserTarget) {
        if (selectedTab != TAB_HOME || browserTarget != null) return@LaunchedEffect
        val s = treeUriString ?: return@LaunchedEffect
        loading = true
        val uri = Uri.parse(s)
        val list = withContext(Dispatchers.IO) {
            runCatching { SafFileRepository.listArchiveFiles(context, uri) }.getOrDefault(emptyList())
        }
        val name = withContext(Dispatchers.IO) {
            runCatching { SafFileRepository.folderDisplayName(context, uri) }.getOrDefault("")
        }
        archives = list
        folderName = name
        // 目录刷新后同步已补齐的分卷，首卷后来加入时也保留选择。
        selected = selected?.let { previous ->
            list.firstOrNull { it.name == previous.name && it.volumes.any { part -> part.uri == previous.uri } }
        }
        loading = false
        message = if (list.isEmpty()) "该文件夹里没有找到可解压的文件" else null
    }

    // 启动时：初始化默认文件夹、恢复未完成任务、自动检查更新
    LaunchedEffect(Unit) {
        // 旧版打开过的 APK 可能仍占用数 GB 缓存。
        launch(Dispatchers.IO) {
            InstallCleanup.discardUnusedRecords(context)
            File(context.cacheDir, "open_tmp").listFiles()?.forEach {
                if (it.extension.equals("apk", ignoreCase = true)) it.delete()
            }
        }
        // 兼容旧版本：已有上次使用的文件夹但还没有默认文件夹时，自动设为默认
        if (FolderPrefs.defaultFolder(context) == null) {
            FolderPrefs.lastFolder(context)?.let { last ->
                val name = runCatching {
                    SafFileRepository.folderDisplayName(context, Uri.parse(last))
                }.getOrDefault("我的文件夹")
                FolderPrefs.setDefaultFolder(context, last, name)
                defaultFolderUri = last
            }
        }
        val pending = PendingExtractStore.load(context)
        if (pending != null && !ExtractStatus.state.value.running) {
            ExtractStatus.reset()
            ExtractService.start(context, pending)
            message = "检测到上次未完成的任务，已自动继续解压"
        }
        if (UpdateManager.isNetworkAvailable(context)) {
            checkUpdate(manual = false)
        }
    }

    // 处理通知点击、桌面快捷方式等界面指令
    LaunchedEffect(uiCommand) {
        val cmd = uiCommand ?: return@LaunchedEffect
        when (cmd.type) {
            UiCommand.BROWSE, UiCommand.OPEN_FOLDER -> {
                browserTarget = null
                selectedTab = TAB_FILES
            }
            UiCommand.RECENT_RESULT -> {
                val latest = RecentExtractStore.latest(context)
                if (latest != null) {
                    browserTarget = BrowserTarget(
                        Uri.parse(latest.outputTreeUri), latest.outputDocId, latest.outputTitle
                    )
                    selectedTab = TAB_FILES
                } else {
                    selectedTab = TAB_HOME
                    message = "暂无最近解压记录"
                }
            }
            UiCommand.OPEN_RESULT -> {
                val tree = cmd.treeUri
                val doc = cmd.docId
                if (tree != null && doc != null) {
                    browserTarget = BrowserTarget(Uri.parse(tree), doc, cmd.title ?: "解压结果")
                    selectedTab = TAB_FILES
                }
            }
        }
        UiCommandBus.clear()
    }

    // 解压完成/回到前台时刷新“最近解压”和密码本
    LaunchedEffect(status.done, status.error, resumeTick, refreshKey) {
        recentList = RecentExtractStore.list(context)
        vaultEntries = PasswordVault.entries(context)
    }

    // 文件页：来自“查看解压结果/浏览”的目标，或直接用当前文件夹作为根目录
    val filesTarget: BrowserTarget? = when {
        browserTarget != null -> browserTarget
        selectedTab == TAB_FILES && treeUriString != null -> {
            val uri = Uri.parse(treeUriString)
            BrowserTarget(
                treeUri = uri,
                docId = DocumentsContract.getTreeDocumentId(uri),
                title = folderName.ifBlank { "当前文件夹" }
            )
        }
        else -> null
    }
    if (filesTarget != null) {
        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                key(filesTarget.treeUri, filesTarget.docId) {
                    FileBrowserScreen(
                        treeUri = filesTarget.treeUri,
                        startDocId = filesTarget.docId,
                        startTitle = filesTarget.title,
                        onInstallApk = installApk,
                        onExit = {
                            browserTarget = null
                            if (selectedTab == TAB_FILES) selectedTab = TAB_HOME
                            refreshKey++
                        }
                    )
                }
            }
            BottomNav(
                current = TAB_FILES,
                onSelect = { idx ->
                    browserTarget = null
                    selectedTab = idx
                    if (idx == TAB_HOME) refreshKey++
                }
            )
        }
        return
    }

    if (selectedTab == TAB_FILES) {
        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Text(
                        "还没有选择文件夹",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "先在设置里选择文件夹",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { selectedTab = TAB_SETTINGS },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("去设置")
                    }
                }
            }
            BottomNav(
                current = TAB_FILES,
                onSelect = { idx ->
                    selectedTab = idx
                    if (idx == TAB_HOME) refreshKey++
                }
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 渐变头部
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(HeaderStart, HeaderEnd)))
                .padding(horizontal = 20.dp, vertical = 18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (selectedTab == TAB_SETTINGS) "设置" else "译盒",
                        color = Color.White,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (selectedTab == TAB_SETTINGS) "文件夹 · 打开方式 · 后台 · 更新"
                        else "解压 · 翻译工具箱",
                        color = Color.White.copy(alpha = 0.86f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (selectedTab == TAB_HOME && treeUriString != null) {
                    TextButton(onClick = { refreshKey++ }) {
                        Text("刷新", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selectedTab == TAB_SETTINGS) {
                    message?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    }
                // 选择文件夹
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "压缩包文件夹",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            if (folderName.isNotEmpty()) {
                                "当前：$folderName" +
                                    if (treeUriString != null && treeUriString == defaultFolderUri) "（默认文件夹）" else ""
                            } else {
                                "选择存放压缩包的文件夹"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { treeLauncher.launch(null) },
                            enabled = !status.running,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                        ) {
                            Text(
                                if (treeUriString == null) "选择文件夹" else "更换文件夹",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (treeUriString != null) {
                            OutlinedButton(
                                onClick = {
                                    val s = treeUriString ?: return@OutlinedButton
                                    val uri = Uri.parse(s)
                                    browserTarget = BrowserTarget(
                                        treeUri = uri,
                                        docId = DocumentsContract.getTreeDocumentId(uri),
                                        title = folderName.ifBlank { "当前文件夹" }
                                    )
                                },
                                enabled = !status.running,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(46.dp)
                            ) {
                                Text("浏览当前文件夹的内容")
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val s = treeUriString ?: return@OutlinedButton
                                    if (FolderPrefs.isBookmarked(context, s)) {
                                        FolderPrefs.removeBookmark(context, s)
                                        message = "已取消收藏"
                                    } else {
                                        FolderPrefs.addBookmark(
                                            context, s,
                                            folderName.ifBlank { "收藏文件夹" }
                                        )
                                        message = "已收藏当前文件夹"
                                    }
                                    bookmarks = FolderPrefs.bookmarks(context)
                                },
                                enabled = treeUriString != null && !status.running,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f).height(44.dp)
                            ) {
                                Text(
                                    if (treeUriString?.let { FolderPrefs.isBookmarked(context, it) } == true)
                                        "取消收藏" else "收藏文件夹"
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    val s = treeUriString ?: return@OutlinedButton
                                    FolderPrefs.setDefaultFolder(
                                        context, s,
                                        folderName.ifBlank { "我的文件夹" }
                                    )
                                    defaultFolderUri = s
                                    message = "已设为默认文件夹"
                                },
                                enabled = treeUriString != null &&
                                    treeUriString != defaultFolderUri && !status.running,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f).height(44.dp)
                            ) {
                                Text(
                                    if (treeUriString != null && treeUriString == defaultFolderUri)
                                        "已是默认" else "设为默认"
                                )
                            }
                        }
                    }
                }

                // 收藏的文件夹
                if (bookmarks.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "收藏文件夹",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            bookmarks.forEach { bm ->
                                val isDefault = bm.uri == defaultFolderUri
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            treeUriString = bm.uri
                                            FolderPrefs.setLastFolder(context, bm.uri)
                                        }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            bm.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (bm.uri == treeUriString) FontWeight.SemiBold
                                            else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            if (isDefault) "默认文件夹 · 点击进入" else "点击进入",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = {
                                        FolderPrefs.setDefaultFolder(context, bm.uri, bm.name)
                                        defaultFolderUri = bm.uri
                                        treeUriString = bm.uri
                                        FolderPrefs.setLastFolder(context, bm.uri)
                                        message = "已设为默认文件夹：${bm.name}"
                                    }) {
                                        Text(if (isDefault) "默认" else "设为默认")
                                    }
                                    TextButton(onClick = {
                                        FolderPrefs.removeBookmark(context, bm.uri)
                                        bookmarks = FolderPrefs.bookmarks(context)
                                        message = "已移除收藏：${bm.name}"
                                    }) {
                                        Text("移除")
                                    }
                                }
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "解压成功后删除原压缩包",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = deleteSources,
                                onCheckedChange = { enabled ->
                                    if (enabled) confirmDeleteSources = true
                                    else {
                                        SourceCleanup.setEnabled(context, false)
                                        deleteSources = false
                                    }
                                }
                            )
                        }
                        Text(
                            "解压并写入成功后立即删除原包和同组分卷，保留解出的文件。无需安装 APK，失败或取消时保留原包。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "安装成功后自动清理",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = cleanupEnabled,
                                onCheckedChange = { enabled ->
                                    if (enabled) confirmCleanup = true
                                    else {
                                        InstallCleanup.setEnabled(context, false)
                                        cleanupEnabled = false
                                        scope.launch(Dispatchers.IO) { InstallCleanup.discardUnusedRecords(context) }
                                    }
                                }
                            )
                        }
                        Text(
                            if (deleteSources) "通过译盒安装本次新解出的全部 APK 后，再清理解出的文件。原包在解压成功时已单独处理。"
                            else "通过译盒安装本次新解出的全部 APK 并收到成功确认后，删除解出的文件、原压缩包和同组分卷。取消或失败时保留文件。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (confirmDeleteSources) {
                    AlertDialog(
                        onDismissRequest = { confirmDeleteSources = false },
                        title = { Text("解压后立即删除原包？") },
                        text = { Text("从下次解压开始，文件全部写入成功后会直接删除原包和同组分卷，包括当作压缩包使用的图片或视频。即使之后没有安装 APK，原包也已删除。此操作无法撤销。") },
                        confirmButton = {
                            TextButton(onClick = {
                                SourceCleanup.setEnabled(context, true)
                                deleteSources = true
                                confirmDeleteSources = false
                            }) { Text("确认开启") }
                        },
                        dismissButton = { TextButton(onClick = { confirmDeleteSources = false }) { Text("取消") } }
                    )
                }
                if (confirmCleanup) {
                    AlertDialog(
                        onDismissRequest = { confirmCleanup = false },
                        title = { Text("开启安装后自动清理？") },
                        text = { Text(if (deleteSources) "安装成功后还会删除本次解出的 APK、说明等文件。此操作无法撤销。"
                            else "安装成功后会直接删除本次解出的 APK、说明等文件，以及原压缩包和全部分卷。用作压缩包的原图或视频也会删除。此操作无法撤销。") },
                        confirmButton = {
                            TextButton(onClick = {
                                InstallCleanup.setEnabled(context, true)
                                cleanupEnabled = true
                                confirmCleanup = false
                            }) { Text("确认开启") }
                        },
                        dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text("取消") } }
                    )
                }

                // 密码本
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "密码本",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            if (vaultEntries.isNotEmpty()) {
                                TextButton(onClick = {
                                    PasswordVault.clear(context)
                                    vaultEntries = emptyList()
                                    message = "已清空密码本"
                                }) { Text("清空") }
                            }
                        }
                        if (vaultEntries.isEmpty()) {
                            Text(
                                "解压成功的密码会自动记住，下次自动填入",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            vaultEntries.forEach { entry ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            entry.archiveKey,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            entry.password,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    TextButton(onClick = {
                                        PasswordVault.remove(context, entry.archiveKey)
                                        vaultEntries = PasswordVault.entries(context)
                                    }) { Text("删除") }
                                }
                            }
                        }
                    }
                }

                // 打开方式与默认解压应用
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "打开方式与默认应用",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "长按压缩包选「用其他方式打开」即可看到译盒。想设为默认，点下面按钮到系统里允许，或测试后选「始终」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { openDefaultAppSettings(context) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text("设为默认解压应用")
                        }
                        OutlinedButton(
                            onClick = {
                                if (!launchDefaultAppTest(context)) {
                                    message = "无法调起系统选择器"
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text("用压缩包测试一次")
                        }
                    }
                }

                // 后台保活提示
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "后台解压说明",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "切到后台或锁屏会继续解压；小米/澎湃建议把省电策略设为「无限制」并允许自启动。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { openBatterySettings(context) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text("关闭电池优化")
                        }
                        OutlinedButton(
                            onClick = {
                                val next = !overlayEnabled
                                overlayEnabled = next
                                if (next) {
                                    ExtractService.enableOverlay(context)
                                    if (!Settings.canDrawOverlays(context)) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                    Uri.parse("package:${context.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                        message = "请授予悬浮窗权限，授权后解压时会显示悬浮进度"
                                    } else {
                                        message = "已开启悬浮窗进度，立即生效"
                                    }
                                } else {
                                    ExtractService.disableOverlay(context)
                                    message = "已关闭悬浮窗进度"
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text(if (overlayEnabled) "关闭悬浮窗进度" else "开启悬浮窗进度")
                        }
                    }
                }
                // 关于与更新
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "关于与更新",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "当前版本 v${UpdateManager.currentVersionName(context)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { checkUpdate(true) },
                                enabled = !updateChecking && !downloading,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.height(40.dp)
                            ) {
                                Text(if (updateChecking) "检查中…" else "检查更新")
                            }
                        }
                        TextButton(onClick = { ExtractService.testNotification(context) }) {
                            Text(
                                "发送测试通知（检查通知栏图标）",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        updateInfo?.let { info ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "发现新版本 v${info.versionName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                if (info.notes.isNotBlank()) {
                                    Text(
                                        info.notes,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                if (downloading) {
                                    if (downloadPercent > 0) {
                                        LinearProgressIndicator(
                                            progress = { downloadPercent / 100f },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(8.dp)
                                                .clip(RoundedCornerShape(4.dp)),
                                            color = MaterialTheme.colorScheme.primary,
                                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        Text(
                                            "下载中 ${downloadPercent}%",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    } else {
                                        LinearProgressIndicator(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(8.dp)
                                                .clip(RoundedCornerShape(4.dp)),
                                            color = MaterialTheme.colorScheme.primary,
                                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        Text(
                                            "下载中，已获取 ${formatSize(downloadBytes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            val file = downloadedApk
                                            if (file != null && file.exists()) {
                                                installUpdate(file)
                                            } else {
                                                startDownload(info)
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth().height(42.dp)
                                    ) {
                                        Text(if (downloadedApk?.exists() == true) "重新安装更新" else "下载并安装更新")
                                    }
                                }
                            }
                        }
                        updateMessage?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        updateError?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }

            } else {
                // 首次使用：引导创建“我的文件夹”
                if (defaultFolderUri == null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "设置我的文件夹",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                "选一个文件夹作为默认保存位置，解压结果会放在这里。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Button(
                                onClick = { treeLauncher.launch(null) },
                                enabled = !status.running,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(46.dp)
                            ) {
                                Text("选择我的文件夹", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                // 当前文件夹（首页只保留简洁入口，完整管理在设置页）
                if (defaultFolderUri != null || treeUriString != null) {
                    Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (folderName.isNotBlank()) folderName else "未选择压缩包文件夹",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                when {
                                    treeUriString == null -> "未选择，点右侧选择"
                                    treeUriString == defaultFolderUri -> "默认文件夹"
                                    else -> "当前文件夹"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (treeUriString != null) {
                            OutlinedButton(
                                onClick = {
                                    val s = treeUriString ?: return@OutlinedButton
                                    val uri = Uri.parse(s)
                                    browserTarget = BrowserTarget(
                                        treeUri = uri,
                                        docId = DocumentsContract.getTreeDocumentId(uri),
                                        title = folderName.ifBlank { "当前文件夹" }
                                    )
                                },
                                enabled = !status.running,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.height(38.dp)
                            ) {
                                Text("浏览")
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        OutlinedButton(
                            onClick = { treeLauncher.launch(null) },
                            enabled = !status.running,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(38.dp)
                        ) {
                            Text(if (treeUriString == null) "选择" else "更换")
                        }
                    }
                }
                }
                // 从其他应用打开/分享/保存到 进来的文件（可能是单个，也可能是分卷多选）
                incomingFile?.let { batch ->
                    val targetFolder = FolderPrefs.defaultFolder(context) ?: treeUriString
                    val targetName = FolderPrefs.defaultFolderName(context).ifBlank {
                        folderName.ifBlank { "默认文件夹" }
                    }
                    val incomingGroups = archiveGroupsOf(batch)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                if (batch.isMultiple) "收到 ${batch.files.size} 个文件" else "收到文件",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            batch.files.forEach { f ->
                                Text(
                                    f.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                if (targetFolder == null) "请先在上方选择一个文件夹"
                                else "将解压到：$targetName",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            if (incomingGroups.any { it.format == ArchiveFormat.UNKNOWN }) {
                                Text(
                                    "不是常见压缩包后缀，将按内容识别",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            incomingGroups.forEach { group ->
                                group.volumeIssue?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error)
                                }
                                Button(
                                    onClick = {
                                        val target = FolderPrefs.defaultFolder(context) ?: treeUriString
                                        if (target == null) {
                                            message = "请先选择文件夹作为默认保存位置"
                                        } else {
                                            startIncomingExtraction(group, target)
                                        }
                                    },
                                    enabled = !status.running && targetFolder != null && group.volumeIssue == null,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().height(44.dp)
                                ) {
                                    Text(
                                        if (incomingGroups.size > 1 || group.isMultiVolume) {
                                            "解压 ${group.name}" +
                                                if (group.isMultiVolume) "（${group.volumeCount} 卷）" else ""
                                        } else {
                                            "解压到文件夹"
                                        }
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val target = FolderPrefs.defaultFolder(context) ?: treeUriString
                                        if (target == null) {
                                            message = "请先选择文件夹作为默认保存位置"
                                        } else {
                                            saveIncomingFiles(batch, target)
                                        }
                                    },
                                    enabled = !savingIncoming && !status.running && targetFolder != null,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f).height(44.dp)
                                ) {
                                    Text(if (savingIncoming) "保存中…" else "保存到文件夹")
                                }
                                OutlinedButton(
                                    onClick = { IncomingFileBus.clear() },
                                    enabled = !savingIncoming,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f).height(44.dp)
                                ) {
                                    Text("取消")
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "收到压缩包后自动解压",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Text(
                                        "下次生效，直接解压到我的文件夹",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                    )
                                }
                                Switch(
                                    checked = autoExtractIncoming,
                                    onCheckedChange = { checked ->
                                        autoExtractIncoming = checked
                                        context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
                                            .edit()
                                            .putBoolean("auto_extract_incoming", checked)
                                            .apply()
                                    }
                                )
                            }
                        }
                    }
                }
                if (loading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "正在扫描压缩包…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                message?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }

                if (archives.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    ) {
                        Text(
                            "压缩包",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "共 ${archives.size} 个",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 压缩包列表
                archives.forEach { archive ->
                    val isSelected = selected?.uri == archive.uri
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !status.running) {
                                selected = archive
                                password = PasswordVault.passwordFor(context, archive.name) ?: ""
                            },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface
                        ),
                        border = BorderStroke(
                            1.5.dp,
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = if (isSelected) 0.dp else 1.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(formatColor(archive.format)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    badgeLabel(archive.format),
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    archive.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    buildString {
                                        append(formatSize(archive.size))
                                        if (archive.isMultiVolume) append(" · 分卷 ${archive.volumeCount} 个")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "✓",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                // 解压设置
                selected?.let { archive ->
                    val outFolder = VolumeResolver.baseName(archive.name) + "_extracted"
                    // 默认解压到当前文件夹；可手动选择“我的文件夹”
                    val outputTree = if (useDefaultFolderForOutput) {
                        defaultFolderUri ?: treeUriString
                    } else {
                        treeUriString ?: defaultFolderUri
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "解压设置",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            val targetName = when {
                                outputTree == null -> "未选择"
                                outputTree == defaultFolderUri ->
                                    FolderPrefs.defaultFolderName(context).ifBlank { "我的文件夹" }
                                else -> folderName.ifBlank { "当前文件夹" }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                OutlinedButton(
                                    onClick = { useDefaultFolderForOutput = false },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f).height(40.dp)
                                ) {
                                    Text(
                                        if (!useDefaultFolderForOutput) "● 当前文件夹" else "当前文件夹"
                                    )
                                }
                                if (defaultFolderUri != null) {
                                    OutlinedButton(
                                        onClick = { useDefaultFolderForOutput = true },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f).height(40.dp)
                                    ) {
                                        Text(
                                            if (useDefaultFolderForOutput) "● 我的文件夹" else "我的文件夹"
                                        )
                                    }
                                }
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("压缩包：${archive.name}", style = MaterialTheme.typography.bodySmall)
                                archive.volumeIssue?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error)
                                }
                                Text(
                                    "输出到：$targetName / $outFolder",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    if (previewLoading) return@OutlinedButton
                                    previewLoading = true
                                    message = null
                                    val pwd = password.takeIf { it.isNotEmpty() }
                                    val targetArchive = archive
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            runCatching {
                                                ArchivePreviewLoader.load(context, targetArchive, pwd, 200)
                                            }
                                        }
                                        previewLoading = false
                                        res.onSuccess {
                                            previewArchiveName = targetArchive.name
                                            previewInfo = it
                                        }.onFailure { e ->
                                            message = "预览失败：${e.message ?: e.javaClass.simpleName}"
                                        }
                                    }
                                },
                                enabled = !previewLoading && !status.running && archive.volumeIssue == null,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(44.dp)
                            ) {
                                Text(if (previewLoading) "正在读取内容…" else "预览压缩包内容")
                            }
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text("密码（没有则留空）") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "留空只会尝试密码本中已记住的密码，不会自动穷举破解。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    val s = outputTree ?: return@Button
                                    ensureNotifPermission()
                                    ExtractStatus.reset()
                                    val pwd = password.takeIf { it.isNotEmpty() }
                                    if (pwd != null) PasswordVault.save(context, archive.name, pwd)
                                    val request = ExtractRequest(
                                        archiveName = archive.name,
                                        format = archive.format,
                                        volumeUris = archive.volumes.map { it.uri },
                                        password = pwd,
                                        outputTreeUri = Uri.parse(s),
                                        outputFolderName = outFolder
                                    )
                                    ExtractService.start(context, request)
                                },
                                enabled = !status.running && outputTree != null && archive.volumeIssue == null,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(50.dp)
                            ) {
                                Text("开始解压", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // 进度卡片
                if (status.running || status.done || status.error != null || status.stage == "已取消") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    status.stage,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    "${status.percent}%",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            LinearProgressIndicator(
                                progress = { status.percent / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.primaryContainer
                            )
                            status.foundPassword?.let { pwd ->
                                Text(
                                    "已从密码本找到密码：$pwd",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (status.currentFile.isNotEmpty()) {
                                Text(
                                    status.currentFile,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            status.error?.let {
                                Text(
                                    it,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.errorContainer)
                                        .padding(12.dp)
                                )
                            }
                            if (status.done) {
                                Text(
                                    "已输出到：${status.outputFolderName}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.secondaryContainer)
                                        .padding(12.dp)
                                )
                                val parentTree = status.outputTreeUri
                                    ?: treeUriString?.let { Uri.parse(it) }
                                val outDocId = status.outputUri?.let { outUri ->
                                    runCatching { DocumentsContract.getDocumentId(outUri) }.getOrNull()
                                }
                                if (parentTree != null && outDocId != null) {
                                    Button(
                                        onClick = {
                                            browserTarget = BrowserTarget(
                                                treeUri = parentTree,
                                                docId = outDocId,
                                                title = status.outputFolderName.ifBlank { "解压结果" }
                                            )
                                            selectedTab = TAB_FILES
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth().height(46.dp)
                                    ) {
                                        Text("打开解压结果", fontWeight = FontWeight.SemiBold)
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                if (sharingResult) return@OutlinedButton
                                                sharingResult = true
                                                val treeStr = parentTree
                                                scope.launch {
                                                    val res = withContext(Dispatchers.IO) {
                                                        runCatching {
                                                            zipSafFolderToCache(
                                                                context, treeStr, outDocId,
                                                                status.outputFolderName.ifBlank { "解压结果" }
                                                            )
                                                        }
                                                    }
                                                    sharingResult = false
                                                    res.onSuccess { file ->
                                                        if (!shareExtractedResult(context, file)) {
                                                            message = "无法调起分享"
                                                        }
                                                    }.onFailure { e ->
                                                        message = "打包分享失败：${e.message ?: e.javaClass.simpleName}"
                                                    }
                                                }
                                            },
                                            enabled = !sharingResult,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.weight(1f).height(42.dp)
                                        ) {
                                            Text(if (sharingResult) "打包中…" else "分享结果")
                                        }
                                        if (status.sourceUris.isNotEmpty()) {
                                            OutlinedButton(
                                                onClick = { deleteConfirm = true },
                                                shape = RoundedCornerShape(14.dp),
                                                modifier = Modifier.weight(1f).height(42.dp)
                                            ) {
                                                Text("删除压缩包")
                                            }
                                        }
                                    }
                                }
                            }
                            if (status.running) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    OutlinedButton(
                                        onClick = { ExtractService.togglePause(context) },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f).height(46.dp)
                                    ) {
                                        Text(if (status.paused) "继续解压" else "暂停解压")
                                    }
                                    OutlinedButton(
                                        onClick = { ExtractService.cancel(context) },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f).height(46.dp)
                                    ) {
                                        Text("取消解压")
                                    }
                                }
                            }
                        }
                    }
                }

                // 最近解压记录
                if (recentList.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                "最近解压",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            recentList.take(5).forEach { item: RecentExtract ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            browserTarget = BrowserTarget(
                                                Uri.parse(item.outputTreeUri),
                                                item.outputDocId,
                                                item.outputTitle
                                            )
                                            selectedTab = TAB_FILES
                                        }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            item.outputTitle,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (item.archiveName.isNotBlank() && item.archiveName != item.outputTitle) {
                                            Text(
                                                "来自 ${item.archiveName}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Text(
                                        "查看",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        BottomNav(
            current = selectedTab,
            onSelect = { idx ->
                selectedTab = idx
                if (idx == TAB_HOME) refreshKey++
            }
        )
    }

    previewInfo?.let { info ->
        PreviewDialog(
            name = previewArchiveName,
            info = info,
            onClose = { previewInfo = null }
        )
    }

    if (deleteConfirm) {
        AlertDialog(
            onDismissRequest = { deleteConfirm = false },
            title = { Text("删除压缩包") },
            text = { Text("解压已完成，删除原压缩包「${status.archiveName}」吗？") },
            confirmButton = {
                TextButton(onClick = {
                    deleteConfirm = false
                    val uris = status.sourceUris
                    scope.launch {
                        val failed = withContext(Dispatchers.IO) {
                            uris.count { uri ->
                                runCatching {
                                    val doc = DocumentFile.fromSingleUri(context, uri)
                                    doc?.delete() == true || context.contentResolver.delete(uri, null, null) > 0
                                }.getOrDefault(false).not()
                            }
                        }
                        refreshKey++
                        message = if (failed == 0) "已删除压缩包" else "有 $failed 个文件未能删除"
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirm = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PreviewDialog(
    name: String,
    info: ArchivePreview,
    onClose: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Text(
                "预览：$name",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "共 ${info.totalCount} 个文件，解压后约 ${formatSize(info.totalSize)}" +
                        if (info.hasUnknownSize) "（部分大小未知）" else "",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (info.totalSize > 2L * 1024 * 1024 * 1024) {
                    Text(
                        "解压后非常大，请确认手机剩余空间充足",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(Modifier.height(4.dp))
                info.entries.forEach { e ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            e.name,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (e.size >= 0) formatSize(e.size) else "未知",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (info.truncated) {
                    Text(
                        "……仅显示前 ${info.entries.size} 个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("关闭") }
        }
    )
}

@Composable
private fun BottomNav(current: Int, onSelect: (Int) -> Unit) {
    val items = listOf("首页", "文件", "设置")
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items.forEachIndexed { idx, title ->
                val selected = idx == current
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer
                            else Color.Transparent
                        )
                        .clickable { onSelect(idx) }
                        .padding(vertical = 12.dp),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** 把 SAF 输出文件夹打包成缓存里的 ZIP，用于「分享结果」 */
private fun zipSafFolderToCache(
    context: Context,
    treeUri: Uri,
    docId: String,
    folderTitle: String
): File {
    val resolver = context.contentResolver
    val safeName = folderTitle.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "解压结果" }
    val outDir = File(context.cacheDir, "share_tmp").apply { deleteRecursively(); mkdirs() }
    val outFile = File(outDir, "$safeName.zip")
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )

    fun childrenOf(parentDocId: String): List<Triple<String, String, Boolean>> {
        val result = ArrayList<Triple<String, String, Boolean>>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val id = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else continue
                val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else ""
                result.add(Triple(id, name, mime == DocumentsContract.Document.MIME_TYPE_DIR))
            }
        }
        return result
    }

    ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
        fun walk(parentDocId: String, prefix: String) {
            childrenOf(parentDocId).forEach { (id, name, isDir) ->
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (isDir) {
                    walk(id, rel)
                } else {
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    zos.putNextEntry(ZipEntry(rel))
                    resolver.openInputStream(childUri)?.use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        walk(docId, "")
    }
    return outFile
}

/** 把打包好的结果 ZIP 通过系统分享出去 */
private fun shareExtractedResult(context: Context, file: File): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "分享解压结果"))
    true
}.getOrDefault(false)

private fun openBatterySettings(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val ok = runCatching { context.startActivity(direct); true }.getOrDefault(false)
    if (!ok) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private data class BrowserTarget(val treeUri: Uri, val docId: String, val title: String)

/** 跳转到本应用的系统信息页 / 默认应用设置页，让用户手动把译盒设为默认打开方式 */
private fun openDefaultAppSettings(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val candidates = listOf(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
    )
    for (candidate in candidates) {
        val ok = runCatching {
            context.startActivity(candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (ok) return
    }
}

/** 生成一个很小的测试 ZIP，调起系统“打开方式”选择器，用户可选中译盒并设为默认 */
private fun launchDefaultAppTest(context: Context): Boolean {
    return runCatching {
        val dir = File(context.cacheDir, "open_tmp").apply { mkdirs() }
        val zip = File(dir, "default_test.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("测试.txt"))
            zos.write("译盒默认打开测试".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val uri = FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", zip
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/zip")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "选择「译盒」并设为默认"))
        true
    }.getOrDefault(false)
}

/** 把外部收到的文件按分卷规则聚合成压缩包列表（单文件即一组） */
private fun archiveGroupsOf(batch: IncomingBatch): List<ArchiveFile> =
    VolumeResolver.groupFiles(
        batch.files.map { f ->
            ArchiveFile(
                name = f.name,
                uri = f.uri,
                size = 0,
                format = VolumeResolver.formatFromName(f.name)
            )
        }
    )

private fun formatColor(format: ArchiveFormat): Color = when (format) {
    ArchiveFormat.ZIP -> Color(0xFFFF8A3D)
    ArchiveFormat.SEVEN_Z -> Color(0xFF0EA5A5)
    ArchiveFormat.RAR -> Color(0xFF8B5CF6)
    ArchiveFormat.TAR -> Color(0xFF3B82F6)
    ArchiveFormat.GZIP -> Color(0xFF22A06B)
    ArchiveFormat.BZIP2 -> Color(0xFFB45309)
    ArchiveFormat.XZ -> Color(0xFFDB2777)
    ArchiveFormat.UNKNOWN -> Color(0xFF6B7280)
}

private fun badgeLabel(format: ArchiveFormat): String =
    if (format == ArchiveFormat.UNKNOWN) "包" else format.label

private fun formatSize(bytes: Long): String {
    if (bytes <= 0) return "未知大小"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024
        i++
    }
    return String.format(Locale.US, "%.2f %s", v, units[i])
}
