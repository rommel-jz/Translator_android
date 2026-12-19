package com.rommel.translator.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.service.ExtractService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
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
        } ?: error("无法读取文件夹")
        return result.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    fun docUri(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    fun treeRootId(treeUri: Uri): String = DocumentsContract.getTreeDocumentId(treeUri)
}

/** 文件管理基础操作：新建文件夹、删除、重命名、复制粘贴（均在 SAF 目录树内） */
object SafOperations {

    fun createFolder(context: Context, treeUri: Uri, parentDocId: String, name: String): Boolean {
        val parentUri = SafBrowser.docUri(treeUri, parentDocId)
        return DocumentsContract.createDocument(
            context.contentResolver, parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR, name
        ) != null
    }

    fun delete(context: Context, treeUri: Uri, docId: String): Boolean {
        return DocumentsContract.deleteDocument(context.contentResolver, SafBrowser.docUri(treeUri, docId))
    }

    fun rename(context: Context, treeUri: Uri, docId: String, newName: String): String {
        val renamed = DocumentsContract.renameDocument(
            context.contentResolver, SafBrowser.docUri(treeUri, docId), newName
        ) ?: error("无法重命名文件")
        return DocumentsContract.getDocumentId(renamed)
    }

    /** 同一层共用一份文件名集合，避免每复制一个文件就重新扫描整个目录。 */
    suspend fun copy(
        context: Context,
        treeUri: Uri,
        source: FileEntry,
        destParentDocId: String,
        existing: MutableSet<String>,
        copyRootId: String? = null
    ) {
        val coroutineContext = currentCoroutineContext()
        coroutineContext.ensureActive()
        val resolver = context.contentResolver
        val name = uniqueName(existing, source.name, source.isDir)
        val srcUri = SafBrowser.docUri(treeUri, source.docId)
        val destParentUri = SafBrowser.docUri(treeUri, destParentDocId)
        if (source.isDir) {
            // 从解压结果直接跳转时，导航栈可能不含实际的所有祖先。
            check(source.docId != destParentDocId && source.docId != copyRootId &&
                (copyRootId != null || !DocumentsContract.isChildDocument(resolver, srcUri, destParentUri))
            ) { "不能复制到自身或子文件夹" }
        }
        val mime = if (source.isDir) DocumentsContract.Document.MIME_TYPE_DIR
            else source.mime.ifBlank { "application/octet-stream" }
        val created = DocumentsContract.createDocument(resolver, destParentUri, mime, name)
            ?: error("无法创建：$name")
        try {
            if (source.isDir) {
                val newDirId = DocumentsContract.getDocumentId(created)
                val childNames = mutableSetOf<String>()
                for (child in SafBrowser.listChildren(context, treeUri, source.docId)) {
                    copy(context, treeUri, child, newDirId, childNames, copyRootId ?: newDirId)
                }
            } else {
                val input = resolver.openInputStream(srcUri) ?: error("无法读取源文件")
                input.use { ins ->
                    val output = resolver.openOutputStream(created, "wt") ?: error("无法写入文件")
                    output.use { out ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = ins.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            existing.add(name)
        } catch (e: Exception) {
            // 仅清理本次刚刚创建的未完成副本。
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw e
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
        data class Install(val uri: Uri) : Result()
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
                ext == "apk" -> Result.Install(uri)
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
    onInstallApk: (Uri) -> Unit,
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stack by remember(treeUri, startDocId) { mutableStateOf(listOf(startDocId to startTitle)) }
    val current = stack.last()
    var entries by remember(current) { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember(current) { mutableStateOf(true) }
    var message by remember(current) { mutableStateOf<String?>(null) }
    var textView by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    var refreshKey by remember { mutableStateOf(0) }
    val mediaFormats = remember(current, refreshKey) { mutableStateMapOf<String, ArchiveFormat?>() }
    var clipboard by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var selection by remember(current) { mutableStateOf<FileSelection?>(null) }
    val selectedItems = selection?.items(entries).orEmpty()
    val listState = key(current) { rememberLazyListState() }
    val selecting = selection != null
    var actionItem by remember { mutableStateOf<FileEntry?>(null) }
    var renameTarget by remember { mutableStateOf<FileEntry?>(null) }
    var deleteTargets by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var showNewFolder by remember { mutableStateOf(false) }
    var busyText by remember { mutableStateOf<String?>(null) }
    val extractState by ExtractStatus.state.collectAsState()
    var lastExtractTarget by remember { mutableStateOf<ArchiveFile?>(null) }
    var passwordPromptTarget by remember { mutableStateOf<ArchiveFile?>(null) }

    var operation by remember { mutableStateOf<Job?>(null) }

    fun goBack() {
        when {
            selection != null -> selection = null
            stack.size > 1 -> stack = stack.dropLast(1)
            else -> onExit()
        }
    }

    fun runOperation(label: String, block: suspend () -> Unit) {
        if (busyText != null) return
        busyText = "正在$label…"
        message = null
        operation = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                message = "已取消$label，已完成的操作会保留"
                throw e
            } catch (e: Exception) {
                message = "${label}失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                busyText = null
                refreshKey++
            }
        }
    }

    fun copyToClipboard(items: List<FileEntry>) {
        selection = null
        clipboard = items
        message = null
    }

    fun processBatch(items: List<FileEntry>, label: String, action: suspend (FileEntry) -> Unit) {
        if (items.isEmpty()) return
        runOperation(label) {
            val batch = FileBatch(items)
            try {
                withContext(Dispatchers.IO) {
                    var index = 0
                    batch.process { item ->
                        index++
                        withContext(Dispatchers.Main) {
                            busyText = "正在$label（$index/${items.size}）\n${item.name}"
                        }
                        action(item)
                    }
                }
            } finally {
                selection = null
                clipboard = batch.remaining(clipboard)
            }
            val count = batch.completedCount
            message = if (batch.firstError == null) "已$label $count 项"
                else "${label}成功 $count 项，失败 ${items.size - count} 项。\n${batch.firstError}"
        }
    }

    fun pasteIntoCurrent() {
        if (!canPaste(clipboard, stack.map { it.first })) {
            message = "不能把文件夹粘贴到自身或其子文件夹"
            return
        }
        val names = entries.mapTo(mutableSetOf()) { it.name }
        processBatch(clipboard, "粘贴") { item ->
            SafOperations.copy(context, treeUri, item, current.first, names)
        }
    }

    fun startExtraction(target: ArchiveFile, password: String?) {
        target.volumeIssue?.let {
            message = it
            return
        }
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
        message = null
        scope.launch { listState.scrollToItem(0) }
    }

    fun extractFromBrowser(item: FileEntry) {
        val archives = entries.filter {
            !it.isDir && VolumeResolver.isArchiveName(it.name)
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
                format = mediaFormats[item.docId] ?: VolumeResolver.formatFromName(item.name)
            )
        startExtraction(target, PasswordVault.passwordFor(context, target.name))
    }

    fun shareEntries(items: List<FileEntry>) {
        val mime = shareMime(items) ?: return
        runCatching {
            val uris = items.mapTo(ArrayList()) { SafBrowser.docUri(treeUri, it.docId) }
            val send = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
            send.type = mime
            send.clipData = ClipData.newRawUri(items.first().name, uris.first()).apply {
                for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
            }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(send, "分享文件"))
            selection = null
        }.onFailure {
            message = "分享失败：${it.message ?: it.javaClass.simpleName}"
        }
    }

    LaunchedEffect(current, refreshKey) {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching { SafBrowser.listChildren(context, treeUri, current.first) }
        }
        entries = result.getOrDefault(emptyList())
        result.exceptionOrNull()?.let {
            message = "读取目录失败：${it.message ?: it.javaClass.simpleName}"
        }
        selection = selection?.let { selected ->
            FileSelection(selected.items(entries).mapTo(mutableSetOf()) { it.docId })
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

    BackHandler { goBack() }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(BrowserHeaderStart, BrowserHeaderEnd)))
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (selecting) "取消" else "← 返回",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { goBack() }
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (selecting) "已选 ${selectedItems.size} 项" else current.second,
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (selecting || stack.size > 1) {
                        Text(
                            if (selecting) current.second else "上一级：${stack[stack.size - 2].second}",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (entries.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            selection = selection?.toggleAll(entries) ?: FileSelection()
                            message = null
                        },
                        enabled = !loading
                    ) {
                        Text(
                            when {
                                !selecting -> "多选"
                                selectedItems.size == entries.size -> "取消全选"
                                else -> "全选"
                            },
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (selecting) {
            val hasItems = selectedItems.isNotEmpty() && !loading
            Row(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { copyToClipboard(selectedItems) },
                    enabled = hasItems,
                    modifier = Modifier.weight(1f)
                ) { Text("复制") }
                val hasFolder = selectedItems.any { it.isDir }
                TextButton(
                    onClick = { shareEntries(selectedItems) },
                    enabled = hasItems && !hasFolder,
                    modifier = Modifier.weight(1f)
                ) { Text(if (hasFolder) "仅分享文件" else "分享") }
                TextButton(
                    onClick = { deleteTargets = selectedItems },
                    enabled = hasItems,
                    modifier = Modifier.weight(1f)
                ) { Text("删除", color = if (hasItems) MaterialTheme.colorScheme.error else Color.Unspecified) }
            }
        } else if (clipboard.isNotEmpty()) {
            val clip = clipboard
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
                        if (clip.size == 1) "已复制：${clip.first().name}" else "已复制 ${clip.size} 项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(enabled = !loading, onClick = { pasteIntoCurrent() }) { Text("粘贴到此处") }
                    TextButton(onClick = { clipboard = emptyList() }) { Text("取消") }
                }
            }
        }

        message?.let { notice ->
            Row(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    notice,
                    modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = { message = null }) { Text("关闭") }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = listState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val st = extractState
            val outDocId = st.outputUri?.let { uri ->
                runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            }
            val showDone = st.done && st.outputTreeUri == treeUri && entries.any { it.docId == outDocId }
            if (!selecting && (st.running || showDone || st.error != null || st.stage == "已取消")) {
                item {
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
            }

            if (!selecting) {
                item {
                    OutlinedButton(
                        onClick = { showNewFolder = true },
                        enabled = !loading,
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("新建文件夹") }
                }
            }
            if (loading) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("正在读取目录…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else if (entries.isEmpty()) {
                item {
                    Text(
                        "这个文件夹是空的",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(4.dp)
                    )
                }
            }

            items(entries, key = { it.docId }) { entry ->
                val checked = selection?.ids?.contains(entry.docId) == true
                // 只探测可见的媒体文件，滚动回来复用本次目录的探测结果。
                if (!entry.isDir && !loading && VolumeResolver.isMediaName(entry.name)) {
                    LaunchedEffect(entry, refreshKey) {
                        if (entry.docId !in mediaFormats) {
                            mediaFormats[entry.docId] = withContext(Dispatchers.IO) {
                                SafFileRepository.detectMediaArchive(context, SafBrowser.docUri(treeUri, entry.docId))
                            }
                        }
                    }
                }
                val mediaFormat = mediaFormats[entry.docId]
                val canExtract = !entry.isDir && (mediaFormat != null || VolumeResolver.isArchiveName(entry.name))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { if (selecting) selected = checked }
                        .combinedClickable(
                            enabled = !loading,
                            onClick = {
                                if (selecting) {
                                    selection = selection?.toggle(entry.docId)
                                } else if (entry.isDir) {
                                    stack = stack + (entry.docId to entry.name)
                                } else {
                                    scope.launch {
                                        message = null
                                        when (val r = FileActions.prepare(context, treeUri, entry)) {
                                            is FileActions.Result.Text ->
                                                textView = Triple(r.name, r.content, r.truncated)
                                            is FileActions.Result.Message ->
                                                message = r.text
                                            is FileActions.Result.Install -> onInstallApk(r.uri)
                                            is FileActions.Result.Launch -> {
                                                val err = FileActions.launch(context, r.intent)
                                                if (err != null) message = err.text
                                            }
                                        }
                                    }
                                }
                            },
                            onLongClickLabel = "多选",
                            onLongClick = {
                                message = null
                                selection = (selection ?: FileSelection()).toggle(entry.docId)
                            }
                        ),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface
                    ),
                    border = BorderStroke(
                        1.dp, if (checked) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                    ),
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
                                if (selecting) {
                                    if (entry.isDir) "文件夹" else formatFileSize(entry.size)
                                } else if (entry.isDir) "文件夹 · 点击进入"
                                else if (mediaFormat != null) "${formatFileSize(entry.size)} · 内含 ${mediaFormat.label} 压缩包"
                                else "${formatFileSize(entry.size)} · ${fileHint(entry)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (selecting) {
                            Checkbox(checked = checked, onCheckedChange = null)
                        } else Row(verticalAlignment = Alignment.CenterVertically) {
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
        }
    }

    busyText?.let { status ->
        AlertDialog(
            onDismissRequest = {},
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(status, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            },
            confirmButton = {
                TextButton(onClick = { operation?.cancel() }) { Text("停止") }
            }
        )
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
                    val media = VolumeResolver.isMediaName(item.name)
                    if (!item.isDir && (VolumeResolver.isArchiveName(item.name) || media)) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                extractFromBrowser(item)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (media && mediaFormats[item.docId] == null) "尝试解压" else "解压") }
                    }
                    if (!item.isDir) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                shareEntries(listOf(item))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("分享") }
                    }
                    TextButton(
                        onClick = {
                            copyToClipboard(listOf(item))
                            actionItem = null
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
                            deleteTargets = listOf(item)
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
                    runOperation("重命名") {
                        val newId = withContext(Dispatchers.IO) {
                            SafOperations.rename(context, treeUri, target.docId, n)
                        }
                        clipboard = clipboard.map {
                            if (it.docId == target.docId) it.copy(docId = newId, name = n) else it
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            }
        )
    }

    // 删除确认对话框
    if (deleteTargets.isNotEmpty()) {
        val targets = deleteTargets
        AlertDialog(
            onDismissRequest = { deleteTargets = emptyList() },
            title = { Text("删除 ${targets.size} 项？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        targets.joinToString("、", limit = 3, truncated = "…") { it.name },
                        maxLines = 4, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (targets.any { it.isDir }) "文件夹内的所有内容也会一并删除。此操作无法撤销。"
                        else "此操作无法撤销。"
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTargets = emptyList()
                    processBatch(targets, "删除") { item ->
                        check(SafOperations.delete(context, treeUri, item.docId)) { "文档提供方未能删除此项" }
                    }
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = emptyList() }) { Text("取消") }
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
                        runOperation("新建文件夹") {
                            withContext(Dispatchers.IO) {
                                check(SafOperations.createFolder(context, treeUri, current.first, n)) {
                                    "文档提供方无法创建文件夹"
                                }
                            }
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
