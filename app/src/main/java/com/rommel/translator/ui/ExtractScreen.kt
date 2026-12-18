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
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.prefs.PendingExtractStore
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

@Composable
fun ExtractScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by ExtractStatus.state.collectAsState()
    val incomingFile by IncomingFileBus.incoming.collectAsState()
    val resumeTick by AppEvents.resumeTick.collectAsState()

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

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var updateMessage by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var downloadPercent by remember { mutableStateOf(0) }
    var downloadBytes by remember { mutableStateOf(0L) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }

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
                updateMessage = "v${info.versionName} 下载完成，正在调起安装…"
                if (!UpdateManager.installApk(context, file)) {
                    updateError = "无法调起系统安装器"
                }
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
        ensureNotifPermission()
        ExtractStatus.reset()
        ExtractService.start(
            context,
            ExtractRequest(
                archiveName = archive.name,
                format = archive.format,
                volumeUris = archive.volumes.map { it.uri }.ifEmpty { listOf(archive.uri) },
                password = null,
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

    LaunchedEffect(treeUriString, refreshKey, resumeTick) {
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
        // 当前选中的压缩包如果已被删除/重命名，清空选择
        val sel = selected
        if (sel != null && list.none { it.name == sel.name && it.uri == sel.uri }) {
            selected = null
        }
        loading = false
        message = if (list.isEmpty()) "该文件夹里没有找到可解压的文件" else null
    }

    // 启动时：初始化默认文件夹、恢复未完成任务、自动检查更新
    LaunchedEffect(Unit) {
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

    // 文件页：来自“查看解压结果/浏览”的目标，或直接用当前文件夹作为根目录
    val filesTarget: BrowserTarget? = when {
        browserTarget != null -> browserTarget
        selectedTab == 2 && treeUriString != null -> {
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
                FileBrowserScreen(
                    treeUri = filesTarget.treeUri,
                    startDocId = filesTarget.docId,
                    startTitle = filesTarget.title,
                    onExit = {
                        browserTarget = null
                        if (selectedTab == 2) selectedTab = 0
                        refreshKey++
                    }
                )
            }
            BottomNav(
                current = 2,
                onSelect = { idx ->
                    browserTarget = null
                    selectedTab = idx
                    if (idx == 0) refreshKey++
                }
            )
        }
        return
    }

    if (selectedTab == 2) {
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
                        "先在设置里选择存放压缩包的文件夹，这里就可以浏览文件",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { selectedTab = 1 },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("去设置")
                    }
                }
            }
            BottomNav(
                current = 2,
                onSelect = { idx ->
                    selectedTab = idx
                    if (idx == 0) refreshKey++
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
                        if (selectedTab == 1) "设置" else "译盒",
                        color = Color.White,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (selectedTab == 1) "文件夹 · 打开方式 · 后台运行 · 关于与更新"
                        else "解压 · 翻译工具箱",
                        color = Color.White.copy(alpha = 0.86f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (selectedTab == 0 && treeUriString != null) {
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
            if (selectedTab == 1) {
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
                                "选择存放压缩包的文件夹，会自动记住上次的选择"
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
                            "在文件管理器或浏览器里长按压缩包，选「用其他方式打开 / 打开方式 / 保存到」时，列表里应该会出现译盒。" +
                                "想把译盒设为默认解压应用：先点下面的按钮进入系统设置，在「默认打开 / 打开受支持的链接」里允许译盒；" +
                                "或者点「用压缩包测试一次」，在弹出列表里选译盒并点「始终」（不同手机叫法可能不同，系统不允许应用自己静默设置默认应用）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { openDefaultAppSettings(context) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text("设为默认解压应用（打开系统设置）")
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
                            "切到后台或锁屏后会通过前台服务继续解压；如果系统仍然杀掉了进程，重新打开应用会自动继续上次任务（需保持所选文件夹可访问）。" +
                                "小米/澎湃建议：应用信息 → 省电策略 → 无限制，允许自启动，并在最近任务中下拉锁定本应用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { openBatterySettings(context) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Text("后台运行设置（关闭电池优化）")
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
                            Text(if (overlayEnabled) "关闭悬浮窗进度" else "开启悬浮窗进度（边看视频边解压）")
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
                                                if (!UpdateManager.installApk(context, file)) {
                                                    updateError = "无法调起系统安装器"
                                                }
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
                                "译盒需要一个默认保存位置。点下面的按钮，在系统文件选择器里进入 Download，" +
                                    "新建「译盒」文件夹并选择它。之后打开应用默认进入这里，解压结果也会保存到这里。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Button(
                                onClick = { treeLauncher.launch(null) },
                                enabled = !status.running,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(46.dp)
                            ) {
                                Text("选择 / 创建我的文件夹", fontWeight = FontWeight.SemiBold)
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
                                    treeUriString == null -> "点右侧按钮选择存放压缩包的文件夹"
                                    treeUriString == defaultFolderUri -> "当前文件夹 · 默认文件夹（管理在设置）"
                                    else -> "当前文件夹（管理在设置）"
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
                                    "文件名不是常见压缩包后缀，将按文件内容尝试识别",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            incomingGroups.forEach { group ->
                                Button(
                                    onClick = {
                                        val target = FolderPrefs.defaultFolder(context) ?: treeUriString
                                        if (target == null) {
                                            message = "请先选择文件夹作为默认保存位置"
                                        } else {
                                            startIncomingExtraction(group, target)
                                        }
                                    },
                                    enabled = !status.running && targetFolder != null,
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
                    val isSelected = selected?.name == archive.name
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !status.running) {
                                selected = archive
                                password = ""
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
                                Text(
                                    "输出到：$targetName / $outFolder",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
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
                                "留空并开始解压时，会先尝试常见简单密码（10 位以内的英文、数字、中文弱口令，含数字/短字母穷举）。仅用于自己的或已获授权的压缩包。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    val s = outputTree ?: return@Button
                                    ensureNotifPermission()
                                    ExtractStatus.reset()
                                    val request = ExtractRequest(
                                        archiveName = archive.name,
                                        format = archive.format,
                                        volumeUris = archive.volumes.map { it.uri },
                                        password = password.takeIf { it.isNotEmpty() },
                                        outputTreeUri = Uri.parse(s),
                                        outputFolderName = outFolder
                                    )
                                    ExtractService.start(context, request)
                                },
                                enabled = !status.running && outputTree != null,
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
                                    "已自动尝试出密码：$pwd",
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
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth().height(46.dp)
                                    ) {
                                        Text("查看解压结果", fontWeight = FontWeight.SemiBold)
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
            }
            Spacer(Modifier.height(8.dp))
        }
        BottomNav(
            current = selectedTab,
            onSelect = { idx ->
                selectedTab = idx
                if (idx == 0) refreshKey++
            }
        )
    }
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
