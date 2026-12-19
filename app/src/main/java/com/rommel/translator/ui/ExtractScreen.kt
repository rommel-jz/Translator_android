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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.rommel.translator.AppForegroundState
import com.rommel.translator.ExtractStatus
import com.rommel.translator.IncomingBatch
import com.rommel.translator.IncomingFileBus
import com.rommel.translator.UiCommand
import com.rommel.translator.UiCommandBus
import com.rommel.translator.archive.SafOutput
import com.rommel.translator.archive.StorageCheck
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchivePreview
import com.rommel.translator.archive.ArchivePreviewLoader
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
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
    var folderName by remember(treeUriString) { mutableStateOf("") }
    var archives by remember(treeUriString) { mutableStateOf<List<ArchiveFile>>(emptyList()) }
    var loading by remember(treeUriString) { mutableStateOf(treeUriString != null) }
    var scanFailed by remember(treeUriString) { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var selected by remember(treeUriString) { mutableStateOf<ArchiveFile?>(null) }
    var password by remember(treeUriString) { mutableStateOf("") }
    var useDefaultFolderForOutput by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var browserTarget by rememberSaveable(stateSaver = browserTargetSaver) { mutableStateOf<BrowserTarget?>(null) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var cleanupFromWatch by rememberSaveable { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var autoExtractIncoming by remember {
        mutableStateOf(
            ExtractionOptions.enabled(context, ExtractionOptions.INCOMING)
        )
    }
    var savingIncoming by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewInfo by remember { mutableStateOf<ArchivePreview?>(null) }
    var previewArchiveName by remember { mutableStateOf("") }
    var deleteConfirm by remember(status.running, status.outputUri) { mutableStateOf(false) }
    var taskDismissed by remember(status.running, status.outputUri, status.stage) { mutableStateOf(false) }
    var resultFirst by remember(incomingFile) { mutableStateOf(false) }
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

    val installApk = rememberApkInstaller {
        browserTarget = null
        selectedTab = TAB_HOME
        refreshKey++
    }

    OfferInstallation(status, resumeTick, installApk)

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

    fun startIncomingExtraction(groups: List<ArchiveFile>, targetTree: String, automatic: Boolean = false) {
        val batch = IncomingFileBus.incoming.value ?: return
        if (ExtractStatus.state.value.running || groups.isEmpty() || groups.any { it.volumeIssue != null }) return
        ensureNotifPermission()
        val requests = groups.map { archive ->
            ExtractRequest(
                archiveName = archive.name,
                format = archive.format,
                volumeUris = archive.volumes.map { it.uri }.ifEmpty { listOf(archive.uri) },
                password = PasswordVault.passwordFor(context, archive.name),
                outputTreeUri = Uri.parse(targetTree),
                outputFolderName = VolumeResolver.baseName(archive.name) + "_extracted",
                allowAutoInstall = !automatic
            )
        }
        ExtractService.startBatch(context, requests)
        if (ExtractStatus.state.value.running) {
            val submitted = requests.flatMap { it.volumeUris }.toSet()
            val remaining = batch.files.filter { it.uri !in submitted }
            if (remaining.isEmpty()) IncomingFileBus.clear() else IncomingFileBus.post(remaining)
        }
    }

    fun saveIncomingFiles(batch: IncomingBatch, targetTree: String) {
        if (savingIncoming) return
        savingIncoming = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    SafOutput.saveIncoming(context, Uri.parse(targetTree), batch.files)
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
        browserTarget = null
        selectedTab = TAB_HOME
        if (!autoExtractIncoming || status.running || PendingExtractStore.currentId(context) != null) return@LaunchedEffect
        val targetTree = FolderPrefs.defaultFolder(context) ?: treeUriString ?: return@LaunchedEffect
        val group = archiveGroupsOf(batch).singleOrNull() ?: return@LaunchedEffect
        if (group.volumeIssue != null) return@LaunchedEffect
        val part = group.volumes.singleOrNull()
        if (part != null && !VolumeResolver.isArchiveName(part.name)) {
            if (!VolumeResolver.isProbeCandidate(part.name)) return@LaunchedEffect
            withContext(Dispatchers.IO) {
                SafFileRepository.detectMediaArchive(context, part.uri, part.name)
            } ?: return@LaunchedEffect
        }
        if (IncomingFileBus.incoming.value == batch && autoExtractIncoming) {
            startIncomingExtraction(listOf(group), targetTree, automatic = true)
        }
    }

    LaunchedEffect(status.done, status.batchSummary) {
        if (status.done || status.batchSummary.isNotEmpty()) refreshKey++
    }

    LaunchedEffect(treeUriString, resumeTick) {
        val uri = treeUriString?.let(Uri::parse) ?: return@LaunchedEffect
        folderName = withContext(Dispatchers.IO) {
            runCatching { SafFileRepository.folderDisplayName(context, uri) }.getOrDefault("")
        }
    }

    LaunchedEffect(treeUriString, refreshKey, resumeTick, selectedTab, browserTarget) {
        if (selectedTab != TAB_HOME || browserTarget != null || !AppForegroundState.isForeground) return@LaunchedEffect
        val s = treeUriString ?: return@LaunchedEffect
        loading = true
        val uri = Uri.parse(s)
        val scan = withContext(Dispatchers.IO) {
            runCatching { SafFileRepository.listArchiveFiles(context, uri) }
        }
        val list = scan.getOrDefault(emptyList())
        scanFailed = scan.isFailure
        archives = list
        // 目录刷新后同步已补齐的分卷，首卷后来加入时也保留选择。
        selected = selected?.let { previous ->
            list.firstOrNull { it.name == previous.name && it.volumes.any { part -> part.uri == previous.uri } }
        }
        loading = false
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
        if (ExtractService.resumePending(context)) {
            message = "已继续上次未完成的解压队列"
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
                    settingsPage = null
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
                        onClick = { settingsPage = SettingsPage.FOLDERS; selectedTab = TAB_SETTINGS },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("去设置")
                    }
                }
            }
            BottomNav(
                current = TAB_FILES,
                onSelect = { idx ->
                    settingsPage = null
                    selectedTab = idx
                    if (idx == TAB_HOME) refreshKey++
                }
            )
        }
        return
    }

    val detail = settingsPage.takeIf { selectedTab == TAB_SETTINGS }
    fun leaveSettingsPage() {
        settingsPage = if (detail == SettingsPage.CLEANUP && cleanupFromWatch) SettingsPage.WATCH else null
        cleanupFromWatch = false
    }
    BackHandler(enabled = detail != null) { leaveSettingsPage() }
    val pageScroll = key(selectedTab, detail) { rememberScrollState() }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 渐变头部
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(HeaderStart, HeaderEnd)))
                .heightIn(min = 64.dp)
                .padding(horizontal = 20.dp, vertical = if (selectedTab == TAB_HOME) 8.dp else 18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (detail != null) {
                    TextButton(onClick = { leaveSettingsPage() }) {
                        Text("← 返回", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(
                    detail?.title ?: if (selectedTab == TAB_SETTINGS) "设置" else "译盒",
                    modifier = Modifier.weight(1f),
                    color = Color.White,
                    style = if (selectedTab == TAB_HOME) MaterialTheme.typography.headlineSmall
                        else MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                if (selectedTab == TAB_HOME && treeUriString != null) {
                    TextButton(onClick = { refreshKey++ }) {
                        Text("刷新", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        if (selectedTab == TAB_SETTINGS) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(pageScroll).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (settingsPage) {
                    null -> SettingsHome(
                        folder = FolderPrefs.defaultFolderName(context),
                        passwords = vaultEntries.size,
                        overlay = overlayEnabled,
                        automaticCleanup = InstallCleanup.enabled(context) || SourceCleanup.enabled(context),
                        incoming = autoExtractIncoming,
                        version = if (updateInfo != null) "有新版本" else "v${UpdateManager.currentVersionName(context)}",
                        onOpen = { message = null; cleanupFromWatch = false; settingsPage = it }
                    )
                    SettingsPage.FOLDERS -> {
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
                                        enabled = treeUriString != null && folderName.isNotBlank() && !status.running,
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
                                            treeUriString != defaultFolderUri && folderName.isNotBlank() && !status.running,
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
                    }
                    SettingsPage.WATCH -> WatchSettings(treeUriString) {
                        cleanupFromWatch = true
                        settingsPage = SettingsPage.CLEANUP
                    }
                    SettingsPage.CLEANUP -> CleanupSettings()
                    SettingsPage.PASSWORDS -> PasswordSettings(vaultEntries) { vaultEntries = it }
                    SettingsPage.OPENING -> OpeningSettings(autoExtractIncoming) { autoExtractIncoming = it }
                    SettingsPage.BACKGROUND -> BackgroundSettings(overlayEnabled) { overlayEnabled = it }
                    SettingsPage.ABOUT -> {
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
                    }
                }
            }
        } else {
            val homeList = key(treeUriString) { rememberLazyListState() }
            val latest = status
            val hasResult = latest.done || latest.batchSummary.isNotEmpty() || latest.stage == "已取消"
            val showTask = latest.running || !taskDismissed && (incomingFile == null || resultFirst) &&
                (latest.error != null || selected == null && hasResult)
            val folderArchives = if (incomingFile == null) archives else emptyList()
            val outputTree = latest.outputTreeUri
            val outputId = if (showTask && latest.done) latest.outputUri?.let {
                runCatching { DocumentsContract.getDocumentId(it) }.getOrNull()
            } else null
            val shownRecent = remember(recentList, outputId, outputTree) {
                recentList.filterNot { it.outputDocId == outputId && it.outputTreeUri == outputTree?.toString() }
                    .distinctBy { it.outputTreeUri to it.outputDocId }
            }
            LaunchedEffect(latest.running, latest.error, incomingFile) {
                if (latest.running) resultFirst = true
                if (latest.running || latest.error != null || incomingFile != null) {
                    selected = null
                    homeList.scrollToItem(0)
                }
            }
            LaunchedEffect(message) {
                message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                message = null
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = homeList,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item("overview") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (showTask) {
                            HomeTaskCard(
                                status = latest,
                                sharing = sharingResult,
                                onInstall = installApk,
                                onOpen = if (outputTree == null || outputId == null) null else ({
                                    browserTarget = BrowserTarget(outputTree, outputId, latest.outputFolderName)
                                    selectedTab = TAB_FILES
                                }),
                                onShare = {
                                    if (outputTree != null && outputId != null && !sharingResult) {
                                        sharingResult = true
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    zipSafFolderToCache(context, outputTree, outputId,
                                                        latest.outputFolderName.ifBlank { "解压结果" })
                                                }
                                            }
                                            sharingResult = false
                                            res.onSuccess { file ->
                                                if (!shareExtractedResult(context, file)) message = "无法调起分享"
                                            }.onFailure { e ->
                                                message = "打包分享失败：${e.message ?: e.javaClass.simpleName}"
                                            }
                                        }
                                    }
                                },
                                onDelete = { deleteConfirm = true },
                                onDismiss = { taskDismissed = true }
                            )
                        }
                        if (treeUriString == null && showTask) {
                            WatchStatusLink {
                                settingsPage = SettingsPage.WATCH
                                selectedTab = TAB_SETTINGS
                            }
                        } else if (treeUriString == null) {
                            Card(
                                shape = RoundedCornerShape(20.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("选择压缩包所在的文件夹", style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold)
                                    Text("译盒会列出这里的压缩包，解压结果默认存到同一文件夹。",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Button(
                                        onClick = { treeLauncher.launch(null) },
                                        enabled = !latest.running,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    ) { Text("选择文件夹") }
                                    WatchStatusLink {
                                        settingsPage = SettingsPage.WATCH
                                        selectedTab = TAB_SETTINGS
                                    }
                                }
                            }
                        }
                        incomingFile?.let { batch ->
                            if (showTask) {
                                TextButton(onClick = { taskDismissed = true }, enabled = !latest.running) {
                                    Text("继续处理收到的 ${batch.files.size} 个文件")
                                }
                                return@let
                            }
                            val target = defaultFolderUri ?: treeUriString
                            val targetName = FolderPrefs.defaultFolderName(context).ifBlank {
                                folderName.ifBlank { "默认文件夹" }
                            }
                            HomeIncoming(
                                groups = remember(batch) { archiveGroupsOf(batch) },
                                targetName = targetName.takeIf { target != null },
                                running = latest.running,
                                saving = savingIncoming,
                                automatic = autoExtractIncoming,
                                onAutoChange = { enabled ->
                                    autoExtractIncoming = enabled
                                    ExtractionOptions.set(context, ExtractionOptions.INCOMING, enabled)
                                },
                                onExtract = { groups -> target?.let { startIncomingExtraction(groups, it) } },
                                onSave = { target?.let { saveIncomingFiles(batch, it) } },
                                onDismiss = { IncomingFileBus.clear() }
                            )
                        }
                        treeUriString?.let { tree ->
                            HomeFolderBar(
                                name = folderName,
                                isDefault = tree == defaultFolderUri,
                                loading = loading,
                                empty = archives.isEmpty() && !showTask && incomingFile == null && !scanFailed,
                                enabled = !latest.running,
                                onBrowse = {
                                    val uri = Uri.parse(tree)
                                    browserTarget = BrowserTarget(uri, DocumentsContract.getTreeDocumentId(uri),
                                        folderName.ifBlank { "当前文件夹" })
                                },
                                onChange = { treeLauncher.launch(null) },
                                onWatch = {
                                    settingsPage = SettingsPage.WATCH
                                    selectedTab = TAB_SETTINGS
                                }
                            )
                        }
                        if (scanFailed && !loading) {
                            Text("无法读取当前文件夹，请点「更换」重新授权。", color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (folderArchives.isNotEmpty()) {
                            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("压缩包", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text("${folderArchives.size} 个", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                itemsIndexed(folderArchives, key = { _, archive -> archive.uri.toString() }) { index, archive ->
                    val isSelected = selected?.uri == archive.uri && !latest.running
                    HomeArchiveItem(
                        archive = archive,
                        selected = isSelected,
                        enabled = !latest.running && archive.volumeIssue == null,
                        onSelect = {
                            if (latest.error != null) taskDismissed = true
                            selected = if (isSelected) null else archive
                            password = if (isSelected) "" else PasswordVault.passwordFor(context, archive.name).orEmpty()
                            if (!isSelected) scope.launch { homeList.animateScrollToItem(index + 1) }
                        }
                    ) {
                        val outFolder = VolumeResolver.baseName(archive.name) + "_extracted"
                        val target = if (useDefaultFolderForOutput) defaultFolderUri ?: treeUriString
                            else treeUriString ?: defaultFolderUri
                        val targetName = if (target == defaultFolderUri) {
                            FolderPrefs.defaultFolderName(context).ifBlank { "默认文件夹" }
                        } else folderName.ifBlank { "当前文件夹" }
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "解压到 $targetName / $outFolder",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (defaultFolderUri != null && defaultFolderUri != treeUriString) {
                                    TextButton(onClick = { useDefaultFolderForOutput = !useDefaultFolderForOutput }) {
                                        Text(if (useDefaultFolderForOutput) "用当前目录" else "用默认目录")
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text("密码（可选）") },
                                placeholder = { Text("留空可尝试密码本") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        val uri = target ?: return@Button
                                        taskDismissed = false
                                        ensureNotifPermission()
                                        val pwd = password.takeIf { it.isNotEmpty() }
                                        if (pwd != null) PasswordVault.save(context, archive.name, pwd)
                                        ExtractService.start(context, ExtractRequest(
                                            archiveName = archive.name,
                                            format = archive.format,
                                            volumeUris = archive.volumes.map { it.uri },
                                            password = pwd,
                                            outputTreeUri = Uri.parse(uri),
                                            outputFolderName = outFolder
                                        ))
                                    },
                                    enabled = !previewLoading && target != null,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) { Text("开始解压", fontWeight = FontWeight.SemiBold) }
                                TextButton(
                                    onClick = {
                                        if (previewLoading) return@TextButton
                                        previewLoading = true
                                        val pwd = password.takeIf { it.isNotEmpty() }
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                runCatching { ArchivePreviewLoader.load(context, archive, pwd, 200) }
                                            }
                                            previewLoading = false
                                            res.onSuccess {
                                                previewArchiveName = archive.name
                                                previewInfo = it
                                            }.onFailure { e ->
                                                message = "预览失败：${e.message ?: e.javaClass.simpleName}"
                                            }
                                        }
                                    },
                                    enabled = !previewLoading
                                ) { Text(if (previewLoading) "读取中…" else "预览") }
                            }
                        }
                    }
                }
                if (shownRecent.isNotEmpty()) item("recent") {
                    HomeRecent(shownRecent) { result ->
                        browserTarget = BrowserTarget(Uri.parse(result.outputTreeUri), result.outputDocId, result.outputTitle)
                        selectedTab = TAB_FILES
                    }
                }
            }
        }
        BottomNav(
            current = selectedTab,
            onSelect = { idx ->
                settingsPage = null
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
                    val result = status
                    scope.launch {
                        val failed = withContext(Dispatchers.IO) {
                            result.sourceUris.filter { uri ->
                                if (ExtractStatus.state.value !== result) return@filter true
                                runCatching {
                                    val doc = DocumentFile.fromSingleUri(context, uri)
                                    doc?.delete() == true || context.contentResolver.delete(uri, null, null) > 0
                                }.getOrDefault(false).not()
                            }
                        }
                        ExtractStatus.update { active ->
                            if (active === result) active.copy(sourceUris = failed) else active
                        }
                        refreshKey++
                        message = if (failed.isEmpty()) "已删除压缩包" else "有 ${failed.size} 个文件未能删除"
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
    val context = LocalContext.current
    var available by remember(info) { mutableStateOf<Long?>(null) }
    LaunchedEffect(info) {
        available = withContext(Dispatchers.IO) { context.cacheDir.usableSpace }
    }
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
                available?.let { free ->
                    val warning = StorageCheck.problem(info.totalSize, free, "手机存储")
                    Text(
                        warning ?: "手机可用 ${formatSize(free)}，解压前会复查临时和输出空间",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (warning == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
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

private data class BrowserTarget(val treeUri: Uri, val docId: String, val title: String)

private val browserTargetSaver = androidx.compose.runtime.saveable.listSaver<BrowserTarget?, String>(
    save = { target -> target?.let { listOf(it.treeUri.toString(), it.docId, it.title) }.orEmpty() },
    restore = { values -> if (values.isEmpty()) null else BrowserTarget(Uri.parse(values[0]), values[1], values[2]) }
)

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

internal fun formatSize(bytes: Long): String {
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
