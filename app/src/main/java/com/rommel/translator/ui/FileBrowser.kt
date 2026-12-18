package com.rommel.translator.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.service.ExtractService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** 文件浏览器中的一项（基于 SAF 文档） */
data class FileEntry(
    val docId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val isDir: Boolean
)

/** 通过 SAF 文档树读取目录 */
object SafBrowser {

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE
    )

    fun listChildren(context: Context, treeUri: Uri, parentDocId: String): List<FileEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val result = ArrayList<FileEntry>()
        context.contentResolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
            val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val idxSize = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (cursor.moveToNext()) {
                val id = (if (idxId >= 0) cursor.getString(idxId) else null) ?: continue
                val name = (if (idxName >= 0) cursor.getString(idxName) else null) ?: id
                val mime = (if (idxMime >= 0) cursor.getString(idxMime) else null) ?: ""
                val size = if (idxSize >= 0 && !cursor.isNull(idxSize)) cursor.getLong(idxSize) else 0L
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                result.add(FileEntry(id, name, mime, size, isDir))
            }
        }
        return result.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    fun docUri(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    fun treeRootId(treeUri: Uri): String = DocumentsContract.getTreeDocumentId(treeUri)
}

/** 剪贴板中的待复制项 */
private data class ClipboardItem(val docId: String, val name: String, val isDir: Boolean)

/** 文件管理基础操作：新建文件夹、删除、重命名、复制粘贴（均在 SAF 目录树内） */
object SafOperations {

    fun createFolder(context: Context, treeUri: Uri, parentDocId: String, name: String): Boolean {
        val parentUri = SafBrowser.docUri(treeUri, parentDocId)
        val created = DocumentsContract.createDocument(
            context.contentResolver, parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR, name
        ) ?: return false
        return true
    }

    fun delete(context: Context, treeUri: Uri, docId: String): Boolean {
        return DocumentsContract.deleteDocument(context.contentResolver, SafBrowser.docUri(treeUri, docId))
    }

    fun rename(context: Context, treeUri: Uri, docId: String, newName: String): Boolean {
        return DocumentsContract.renameDocument(
            context.contentResolver, SafBrowser.docUri(treeUri, docId), newName
        ) != null
    }

    /** 把 srcDocId 复制到目标目录 destParentDocId 下；重名自动加 (1)(2)... */
    fun copy(
        context: Context,
        treeUri: Uri,
        srcDocId: String,
        destParentDocId: String,
        desiredName: String,
        isDir: Boolean
    ) {
        val resolver = context.contentResolver
        val existing = SafBrowser.listChildren(context, treeUri, destParentDocId)
            .map { it.name }.toMutableSet()
        val name = uniqueName(existing, desiredName, isDir)
        val destParentUri = SafBrowser.docUri(treeUri, destParentDocId)
        if (isDir) {
            val created = DocumentsContract.createDocument(
                resolver, destParentUri, DocumentsContract.Document.MIME_TYPE_DIR, name
            ) ?: throw IllegalStateException("无法创建文件夹：$name")
            val newDirId = DocumentsContract.getDocumentId(created)
            for (child in SafBrowser.listChildren(context, treeUri, srcDocId)) {
                copy(context, treeUri, child.docId, newDirId, child.name, child.isDir)
            }
        } else {
            val srcUri = SafBrowser.docUri(treeUri, srcDocId)
            val mime = resolver.getType(srcUri)?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            val created = DocumentsContract.createDocument(resolver, destParentUri, mime, name)
                ?: throw IllegalStateException("无法创建文件：$name")
            val input = resolver.openInputStream(srcUri)
                ?: throw IllegalStateException("无法读取源文件：$desiredName")
            val output = resolver.openOutputStream(created, "wt")
                ?: run {
                    input.close()
                    throw IllegalStateException("无法写入文件：$name")
                }
            input.use { ins -> output.use { out -> ins.copyTo(out) } }
        }
    }

    private fun uniqueName(existing: Set<String>, name: String, isDir: Boolean): String {
        if (name !in existing) return name
        val dot = name.lastIndexOf('.')
        val hasExt = !isDir && dot > 0
        val base = if (hasExt) name.substring(0, dot) else name
        val ext = if (hasExt) name.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            if (candidate !in existing) return candidate
            i++
        }
    }
}

/** 打开文件的动作：文本在应用内查看，APK 调起安装器，其他交给系统应用 */
object FileActions {

    val textExtensions: Set<String> = setOf(
        "txt", "log", "json", "xml", "csv", "md", "ini", "cfg", "conf",
        "properties", "srt", "yml", "yaml", "html", "htm", "js", "css", "lua", "rpy"
    )

    private const val MAX_TEXT_BYTES = 2 * 1024 * 1024

    sealed class Result {
        data class Text(val name: String, val content: String, val truncated: Boolean) : Result()
        data class Message(val text: String) : Result()
        data class Launch(val intent: Intent) : Result()
    }

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot >= 0 && dot < name.length - 1) name.substring(dot + 1).lowercase(Locale.US) else ""
    }

    suspend fun prepare(context: Context, treeUri: Uri, entry: FileEntry): Result =
        withContext(Dispatchers.IO) {
            val uri = SafBrowser.docUri(treeUri, entry.docId)
            val ext = extension(entry.name)
            when {
                ext == "apk" -> prepareApkInstall(context, uri, entry.name)
                ext in textExtensions -> {
                    val text = runCatching { readText(context, uri) }.getOrNull()
                    if (text == null) {
                        Result.Message("无法读取文件：${entry.name}")
                    } else {
                        Result.Text(entry.name, text.first, text.second)
                    }
                }
                else -> {
                    val mime = context.contentResolver.getType(uri)
                        ?.takeIf { it.isNotBlank() }
                        ?: entry.mime.takeIf { it.isNotBlank() }
                        ?: "*/*"
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    Result.Launch(intent)
                }
            }
        }

    /** 在主线程调用：启动外部 Intent，失败时返回提示 */
    fun launch(context: Context, intent: Intent): Result.Message? {
        return try {
            context.startActivity(intent)
            null
        } catch (_: ActivityNotFoundException) {
            try {
                val chooser = Intent.createChooser(intent, "选择打开方式").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                null
            } catch (_: Exception) {
                Result.Message("没有可以打开此文件的应用")
            }
        } catch (e: Exception) {
            Result.Message("无法打开文件：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun prepareApkInstall(context: Context, uri: Uri, name: String): Result {
        return try {
            val dir = File(context.cacheDir, "open_tmp").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val outFile = File(dir, if (safeName.endsWith(".apk", true)) safeName else "$safeName.apk")
            val input = context.contentResolver.openInputStream(uri)
                ?: return Result.Message("无法读取安装包：$name")
            input.use { ins -> outFile.outputStream().use { outs -> ins.copyTo(outs) } }
            val apkUri = FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", outFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            Result.Launch(intent)
        } catch (e: Exception) {
            Result.Message("准备安装失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun readText(context: Context, uri: Uri): Pair<String, Boolean> {
        val (bytes, truncated) = context.contentResolver.openInputStream(uri)?.use { ins ->
            val bos = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            var wasTruncated = false
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                val canTake = MAX_TEXT_BYTES - total
                if (canTake <= 0) {
                    wasTruncated = true
                    break
                }
                val take = minOf(n, canTake)
                bos.write(buf, 0, take)
                total += take
                if (take < n) {
                    wasTruncated = true
                    break
                }
            }
            bos.toByteArray() to wasTruncated
        } ?: throw IllegalStateException("无法读取")
        return decodeText(bytes) to truncated
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            try {
                String(bytes, Charset.forName("GBK"))
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
    }
}

private val BrowserHeaderStart = Color(0xFF6A5CFF)
private val BrowserHeaderEnd = Color(0xFF4E8CFF)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileBrowserScreen(
    treeUri: Uri,
    startDocId: String,
    startTitle: String,
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stack by remember(treeUri, startDocId) { mutableStateOf(listOf(startDocId to startTitle)) }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var textView by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    var refreshKey by remember { mutableStateOf(0) }
    var clipboard by remember { mutableStateOf<ClipboardItem?>(null) }
    var actionItem by remember { mutableStateOf<FileEntry?>(null) }
    var renameTarget by remember { mutableStateOf<FileEntry?>(null) }
    var deleteTarget by remember { mutableStateOf<FileEntry?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var busyText by remember { mutableStateOf<String?>(null) }
    val extractState by ExtractStatus.state.collectAsState()
    var lastExtractTarget by remember { mutableStateOf<ArchiveFile?>(null) }
    var passwordPromptTarget by remember { mutableStateOf<ArchiveFile?>(null) }

    val current = stack.last()

    fun runOperation(failurePrefix: String, block: () -> Unit) {
        scope.launch {
            busyText = "正在处理…"
            message = null
            val err = withContext(Dispatchers.IO) { runCatching { block() }.exceptionOrNull() }
            busyText = null
            refreshKey++
            if (err != null) {
                message = "$failurePrefix：${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun pasteIntoCurrent() {
        val clip = clipboard ?: return
        runOperation("粘贴失败") {
            SafOperations.copy(context, treeUri, clip.docId, current.first, clip.name, clip.isDir)
        }
    }

    fun startExtraction(target: ArchiveFile, password: String?) {
        if (ExtractStatus.state.value.running) {
            message = "已有解压任务在进行中"
            return
        }
        val parentDocId = current.first
        ExtractStatus.reset()
        lastExtractTarget = target
        ExtractService.start(
            context,
            ExtractRequest(
                archiveName = target.name,
                format = target.format,
                volumeUris = target.volumes.map { it.uri }.ifEmpty { listOf(target.uri) },
                password = password,
                outputTreeUri = treeUri,
                outputFolderName = VolumeResolver.baseName(target.name) + "_extracted",
                outputParentDocId = parentDocId
            )
        )
        message = "已开始解压：${target.name}"
    }

    fun extractFromBrowser(item: FileEntry) {
        val archives = entries.filter {
            !it.isDir && VolumeResolver.isArchiveName(it.name) && !VolumeResolver.isVideoLikeName(it.name)
        }.map { e ->
            ArchiveFile(
                name = e.name,
                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, e.docId),
                size = e.size,
                format = VolumeResolver.formatFromName(e.name)
            )
        }
        val grouped = VolumeResolver.groupFiles(archives)
        val target = grouped.firstOrNull { g -> g.volumes.any { it.name == item.name } }
            ?: ArchiveFile(
                name = item.name,
                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, item.docId),
                size = item.size,
                format = VolumeResolver.formatFromName(item.name)
            )
        startExtraction(target, PasswordVault.passwordFor(context, target.name))
    }

    fun shareEntry(item: FileEntry) {
        runCatching {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, item.docId)
            val mime = item.mime.ifBlank { "application/octet-stream" }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(item.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "分享文件"))
        }.onFailure {
            message = "分享失败：${it.message ?: it.javaClass.simpleName}"
        }
    }

    LaunchedEffect(current, refreshKey) {
        loading = true
        message = null
        val result = withContext(Dispatchers.IO) {
            runCatching { SafBrowser.listChildren(context, treeUri, current.first) }
        }
        entries = result.getOrDefault(emptyList())
        message = result.exceptionOrNull()?.let {
            "读取目录失败：${it.message ?: it.javaClass.simpleName}"
        }
        loading = false
    }

    // 从文件浏览器发起的解压完成后刷新当前目录，显示新生成的文件夹
    LaunchedEffect(extractState.done) {
        if (extractState.done && extractState.outputTreeUri == treeUri) refreshKey++
    }

    // 文本查看页
    textView?.let { (name, content, truncated) ->
        BackHandler { textView = null }
        TextViewerScreen(
            name = name,
            content = content,
            truncated = truncated,
            onBack = { textView = null }
        )
        return
    }

    BackHandler {
        if (stack.size > 1) stack = stack.dropLast(1) else onExit()
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(BrowserHeaderStart, BrowserHeaderEnd)))
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "← 返回",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            if (stack.size > 1) stack = stack.dropLast(1) else onExit()
                        }
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        current.second,
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (stack.size > 1) {
                        Text(
                            "上一级：${stack[stack.size - 2].second}",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            clipboard?.let { clip ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "已复制：${clip.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { pasteIntoCurrent() }) { Text("粘贴到此处") }
                        TextButton(onClick = { clipboard = null }) { Text("取消") }
                    }
                }
            }

            val st = extractState
            if (st.running || st.done || st.error != null || st.stage == "已取消") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (st.error != null) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.secondaryContainer
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.5.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                st.stage,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            if (st.running) {
                                Text(
                                    "${st.percent}%",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        if (st.running) {
                            LinearProgressIndicator(
                                progress = { st.percent / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.primaryContainer
                            )
                        }
                        if (st.running && st.currentFile.isNotEmpty()) {
                            Text(
                                st.currentFile,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        st.error?.let { err ->
                            Text(
                                err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            if (err.contains("密码") || err.contains("password", ignoreCase = true)) {
                                TextButton(onClick = {
                                    val target = lastExtractTarget
                                    if (target != null) {
                                        passwordPromptTarget = target
                                    } else {
                                        message = "请返回首页重新选择压缩包并输入密码"
                                    }
                                }) { Text("输入密码重试") }
                            }
                        }
                        if (st.done) {
                            Text(
                                "已输出到：${st.outputFolderName}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            val outDocId = st.outputUri?.let { uri ->
                                runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                            }
                            if (outDocId != null) {
                                Button(
                                    onClick = {
                                        stack = stack + (
                                            outDocId to st.outputFolderName.ifBlank { "解压结果" }
                                        )
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.height(38.dp)
                                ) { Text("打开解压结果") }
                            }
                        }
                        if (st.running) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { ExtractService.togglePause(context) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).height(38.dp)
                                ) { Text(if (st.paused) "继续解压" else "暂停解压") }
                                OutlinedButton(
                                    onClick = { ExtractService.cancel(context) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).height(38.dp)
                                ) { Text("取消解压") }
                            }
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = { showNewFolder = true },
                    shape = RoundedCornerShape(12.dp),
                    enabled = busyText == null,
                    modifier = Modifier.height(40.dp)
                ) {
                    Text("新建文件夹")
                }
                busyText?.let { bt ->
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(bt, style = MaterialTheme.typography.bodySmall)
                }
            }

            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("正在读取目录…", style = MaterialTheme.typography.bodySmall)
                }
            }
            message?.let {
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
            if (!loading && entries.isEmpty()) {
                Text(
                    "这个文件夹是空的",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(4.dp)
                )
            }

            entries.forEach { entry ->
                val canExtract = !entry.isDir &&
                    VolumeResolver.isArchiveName(entry.name) &&
                    !VolumeResolver.isVideoLikeName(entry.name)
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (entry.isDir) {
                                    stack = stack + (entry.docId to entry.name)
                                } else {
                                    scope.launch {
                                        message = null
                                        when (val r = FileActions.prepare(context, treeUri, entry)) {
                                            is FileActions.Result.Text ->
                                                textView = Triple(r.name, r.content, r.truncated)
                                            is FileActions.Result.Message ->
                                                message = r.text
                                            is FileActions.Result.Launch -> {
                                                val err = FileActions.launch(context, r.intent)
                                                if (err != null) message = err.text
                                            }
                                        }
                                    }
                                }
                            },
                            onLongClick = { actionItem = entry }
                        ),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.5.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(badgeColor(entry)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                badgeText(entry),
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (entry.isDir) "文件夹 · 点击进入"
                                else "${formatFileSize(entry.size)} · ${fileHint(entry)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (canExtract) {
                                Text(
                                    "解压",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { extractFromBrowser(entry) }
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                )
                            }
                            if (entry.isDir) {
                                Text(
                                    "›",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.titleLarge
                                )
                            }
                            Text(
                                "⋯",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { actionItem = entry }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    // 操作菜单
    actionItem?.let { item ->
        AlertDialog(
            onDismissRequest = { actionItem = null },
            title = {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!item.isDir && VolumeResolver.isArchiveName(item.name) &&
                        !VolumeResolver.isVideoLikeName(item.name)
                    ) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                extractFromBrowser(item)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("解压") }
                    }
                    if (!item.isDir) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                shareEntry(item)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("分享") }
                    }
                    TextButton(
                        onClick = {
                            clipboard = ClipboardItem(item.docId, item.name, item.isDir)
                            actionItem = null
                            message = "已复制「${item.name}」，进入目标文件夹后点“粘贴到此处”"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("复制") }
                    TextButton(
                        onClick = {
                            actionItem = null
                            renameTarget = item
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("重命名") }
                    TextButton(
                        onClick = {
                            actionItem = null
                            deleteTarget = item
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { actionItem = null }) { Text("取消") }
            }
        )
    }

    // 重命名对话框
    renameTarget?.let { target ->
        var newName by remember(target.docId) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text("新名称") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = newName.trim()
                    renameTarget = null
                    if (n.isEmpty() || n == target.name) return@TextButton
                    runOperation("重命名失败") {
                        SafOperations.rename(context, treeUri, target.docId, n)
                    }
                    if (clipboard?.docId == target.docId) clipboard = clipboard?.copy(name = n)
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            }
        )
    }

    // 删除确认对话框
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除") },
            text = {
                Text(
                    "确定删除「${target.name}」吗？" +
                        if (target.isDir) "文件夹内的所有内容也会一并删除。" else ""
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    if (clipboard?.docId == target.docId) clipboard = null
                    runOperation("删除失败") {
                        SafOperations.delete(context, treeUri, target.docId)
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            }
        )
    }

    // 新建文件夹对话框
    if (showNewFolder) {
        var folderName by remember { mutableStateOf("新建文件夹") }
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    singleLine = true,
                    label = { Text("文件夹名称") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = folderName.trim()
                    showNewFolder = false
                    if (n.isNotEmpty()) {
                        runOperation("新建失败") {
                            SafOperations.createFolder(context, treeUri, current.first, n)
                        }
                    }
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolder = false }) { Text("取消") }
            }
        )
    }

    // 需要密码时重试
    passwordPromptTarget?.let { target ->
        var pwd by remember(target.uri) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { passwordPromptTarget = null },
            title = { Text("输入密码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "压缩包：${target.name}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedTextField(
                        value = pwd,
                        onValueChange = { pwd = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("密码") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = pwd.trim()
                    if (p.isNotEmpty()) {
                        passwordPromptTarget = null
                        startExtraction(target, p)
                    }
                }) { Text("开始解压") }
            },
            dismissButton = {
                TextButton(onClick = { passwordPromptTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun TextViewerScreen(
    name: String,
    content: String,
    truncated: Boolean,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(BrowserHeaderStart, BrowserHeaderEnd)))
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "← 返回",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onBack)
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    name,
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (truncated) {
            Text(
                "文件过大，仅显示前 2 MB 内容",
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(10.dp)
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            SelectionContainer {
                Text(
                    content,
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

private fun badgeText(entry: FileEntry): String {
    if (entry.isDir) return "DIR"
    val ext = FileActions.extension(entry.name)
    return when {
        ext == "apk" -> "APK"
        ext in FileActions.textExtensions -> if (ext.length <= 4) ext.uppercase(Locale.US) else "TXT"
        ext in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg") -> "IMG"
        ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") -> "ZIP"
        ext in setOf("mp4", "mkv", "avi", "mov", "webm") -> "VID"
        ext in setOf("mp3", "wav", "flac", "ogg", "m4a", "aac") -> "音频"
        ext.isEmpty() -> "文件"
        else -> ext.take(3).uppercase(Locale.US)
    }
}

private fun badgeColor(entry: FileEntry): Color {
    if (entry.isDir) return Color(0xFF5B5BFF)
    return when (FileActions.extension(entry.name)) {
        "apk" -> Color(0xFF22A06B)
        in FileActions.textExtensions -> Color(0xFF3B82F6)
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg" -> Color(0xFFDB2777)
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> Color(0xFFFF8A3D)
        "mp4", "mkv", "avi", "mov", "webm" -> Color(0xFF8B5CF6)
        "mp3", "wav", "flac", "ogg", "m4a", "aac" -> Color(0xFF0EA5A5)
        else -> Color(0xFF6B7280)
    }
}

private fun fileHint(entry: FileEntry): String {
    val ext = FileActions.extension(entry.name)
    return when {
        ext == "apk" -> "点击安装"
        ext in FileActions.textExtensions -> "点击查看"
        else -> "点击打开"
    }
}

private fun formatFileSize(bytes: Long): String {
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
