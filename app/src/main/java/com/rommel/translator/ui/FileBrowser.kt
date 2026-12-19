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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.availableName
import com.rommel.translator.archive.copyOutput
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.service.ExtractService
import com.rommel.translator.watch.WatchControl
import com.rommel.translator.watch.WatchFile
import com.rommel.translator.service.TaskQueue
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 通过 SAF 文档树读取目录 */
object SafBrowser {

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )

    fun listChildren(
        context: Context, treeUri: Uri, parentDocId: String,
        requireComplete: Boolean = false, rejectPartial: Boolean = false
    ): List<FileEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        return queryEntries(context, childrenUri, requireComplete, rejectPartial)
    }

    /** 直接查询指定文档，避免每删除一项都重新扫描整个目录。 */
    internal fun currentEntry(context: Context, treeUri: Uri, docId: String): FileEntry? = try {
        queryEntries(context, docUri(treeUri, docId), requireComplete = true)
            .singleOrNull()?.takeIf { it.docId == docId }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun queryEntries(
        context: Context, uri: Uri, requireComplete: Boolean, rejectPartial: Boolean = false
    ): List<FileEntry> {
        val result = ArrayList<FileEntry>()
        val projection = if (rejectPartial) PROJECTION + DocumentsContract.Document.COLUMN_FLAGS else PROJECTION
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (requireComplete) {
                check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                    !cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) { "目录尚未读取完整，请稍后重试" }
            }
            val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val idxSize = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val idxModified = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val idxFlags = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
            while (cursor.moveToNext()) {
                if (requireComplete) check(idxId >= 0 && !cursor.isNull(idxId) && idxName >= 0 &&
                    !cursor.isNull(idxName) && idxMime >= 0 && !cursor.isNull(idxMime)) { "文件信息不完整" }
                val id = (if (idxId >= 0) cursor.getString(idxId) else null) ?: continue
                val name = (if (idxName >= 0) cursor.getString(idxName) else null) ?: id
                if (rejectPartial && idxFlags >= 0 && !cursor.isNull(idxFlags)) {
                    check(cursor.getInt(idxFlags) and DocumentsContract.Document.FLAG_PARTIAL == 0) {
                        "文件尚未下载完成：$name"
                    }
                }
                val mime = (if (idxMime >= 0) cursor.getString(idxMime) else null) ?: ""
                val size = if (idxSize >= 0 && !cursor.isNull(idxSize)) cursor.getLong(idxSize)
                    else if (requireComplete) -1L else 0L
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val modified = if (idxModified >= 0 && !cursor.isNull(idxModified)) cursor.getLong(idxModified) else 0L
                result.add(FileEntry(id, name, mime, size, isDir, modified))
            }
        } ?: error("无法读取文件夹")
        return result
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

    private suspend fun verify(context: Context, treeUri: Uri, item: FileEntry): FileEntry {
        val current = SafBrowser.currentEntry(context, treeUri, item.docId)
        currentCoroutineContext().ensureActive()
        return item.requireCurrent(current)
    }

    suspend fun delete(context: Context, treeUri: Uri, item: FileEntry): Boolean {
        val current = verify(context, treeUri, item)
        return DocumentsContract.deleteDocument(context.contentResolver, SafBrowser.docUri(treeUri, current.docId))
    }

    suspend fun rename(context: Context, treeUri: Uri, item: FileEntry, newName: String): FileEntry {
        val current = verify(context, treeUri, item)
        val renamed = DocumentsContract.renameDocument(
            context.contentResolver, SafBrowser.docUri(treeUri, current.docId), newName
        ) ?: error("无法重命名文件")
        val newId = DocumentsContract.getDocumentId(renamed)
        // 存储服务可能自动编号，修改扩展名后 MIME 类型也可能变化。
        return SafBrowser.currentEntry(context, treeUri, newId) ?: current.copy(docId = newId, name = newName)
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
        val verified = if (copyRootId == null) verify(context, treeUri, source) else source
        val resolver = context.contentResolver
        val name = availableName(existing, source.name, source.isDir)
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
                for (child in SafBrowser.listChildren(context, treeUri, source.docId, requireComplete = true)) {
                    copy(context, treeUri, child, newDirId, childNames, copyRootId ?: newDirId)
                }
            } else {
                val input = resolver.openInputStream(srcUri) ?: error("无法读取源文件")
                input.use { ins ->
                    val output = resolver.openOutputStream(created, "wt") ?: error("无法写入文件")
                    output.use { out ->
                        copyOutput(ins, out, verified.size.takeIf { it >= 0 }) { coroutineContext.ensureActive() }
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
    val focus = LocalFocusManager.current
    val preferences = remember(context) { context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE) }
    var sort by remember {
        val saved = preferences.getString("file_sort", null)
        mutableStateOf(BrowserSort.entries.firstOrNull { it.name == saved } ?: BrowserSort.NAME)
    }
    val modifiedFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    var stack by remember(treeUri, startDocId) { mutableStateOf(listOf(startDocId to startTitle)) }
    val current = stack.last()
    var entries by remember(current) { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loadedKey by remember(current) { mutableStateOf(-1) }
    var searching by remember(current) { mutableStateOf(false) }
    var query by remember(current) { mutableStateOf("") }
    val visibleEntries = remember(entries, query) { filterFiles(entries, query) }
    var loading by remember(current) { mutableStateOf(true) }
    var message by remember(current) { mutableStateOf<String?>(null) }
    var textView by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    var refreshKey by remember { mutableStateOf(0) }
    val probedFormats = remember(current, refreshKey) { mutableStateMapOf<String, ArchiveFormat?>() }
    var clipboard by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var selection by remember(current) { mutableStateOf<FileSelection?>(null) }
    val selectedItems = remember(selection, visibleEntries) { selection?.items(visibleEntries).orEmpty() }
    val listState = key(current, sort, query) { rememberLazyListState() }
    val selecting = selection != null
    var actionItem by remember { mutableStateOf<FileEntry?>(null) }
    var integrityTarget by remember(current) { mutableStateOf<ArchiveFile?>(null) }
    var renameTarget by remember { mutableStateOf<FileEntry?>(null) }
    var deleteTargets by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var compressTargets by remember(current) { mutableStateOf<List<FileEntry>>(emptyList()) }
    var duplicates by remember(current) { mutableStateOf<List<DuplicateGroup>>(emptyList()) }
    val storage = remember(context, treeUri, current) { BrowserFileStorage(context, treeUri, current.first) }
    var showNewFolder by remember { mutableStateOf(false) }
    var busyText by remember { mutableStateOf<String?>(null) }
    val extractState by ExtractStatus.state.collectAsState()
    var hideSummary by remember(extractState.batchSummary) { mutableStateOf(false) }

    var operation by remember { mutableStateOf<Job?>(null) }

    fun goBack() {
        when {
            selection != null -> selection = null
            searching -> {
                searching = false
                query = ""
            }
            stack.size > 1 -> stack = stack.dropLast(1)
            else -> onExit()
        }
    }

    fun runOperation(label: String, refresh: Boolean = true, block: suspend () -> Unit) {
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
                if (refresh) refreshKey++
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

    suspend fun startRequests(requests: List<ExtractRequest>) {
        if (ExtractStatus.state.value.running) {
            val error = TaskQueue.append(context, requests)
            message = error ?: "已追加 ${requests.size} 个任务，可在首页任务中心查看"
            if (error != null) return
        } else {
            ExtractService.startBatch(context, requests)
            if (!ExtractStatus.state.value.running) {
                ExtractStatus.state.value.error?.let { message = it }
                return
            }
        }
        selection = null
        searching = false
        // 清空搜索后会得到一份新的列表状态，搜索前的列表无需再滚动。
        if (query.isEmpty()) scope.launch { listState.scrollToItem(0) }
        query = ""
    }

    fun extractFromBrowser(items: List<FileEntry>, batch: Boolean = false) {
        val directory = entries
        val cached = probedFormats.toMap()
        runOperation("识别压缩包", refresh = false) {
            val plan = withContext(Dispatchers.IO) {
                planExtraction(directory, items) { entry ->
                    // 单项菜单保留“尝试解压”，批量模式只接受探测成功的伪装包。
                    when {
                        !batch -> cached[entry.docId] ?: ArchiveFormat.UNKNOWN
                        entry.docId in cached -> cached[entry.docId]
                        else -> SafFileRepository.detectMediaArchive(
                            context, SafBrowser.docUri(treeUri, entry.docId), entry.name
                        )
                    }
                }
            }
            if (plan.targets.isEmpty()) {
                message = plan.firstIssue ?: "所选项目中没有可以解压的文件"
                return@runOperation
            }
            val requests = withContext(Dispatchers.IO) {
                plan.targets.map { target ->
                    currentCoroutineContext().ensureActive()
                    ExtractRequest(
                        archiveName = target.name,
                        format = target.format,
                        volumeUris = target.parts.map { SafBrowser.docUri(treeUri, it.docId) },
                        manualVolumeKey = VolumeResolver.retryVolumeKey(target.parts.first().name),
                        manualFingerprint = WatchControl.manualFingerprint(target.parts.map {
                            WatchFile(it.docId, it.name, it.size, it.modified)
                        }),
                        password = PasswordVault.passwordFor(context, target.name),
                        outputTreeUri = treeUri,
                        outputFolderName = VolumeResolver.baseName(target.name) + "_extracted",
                        outputParentDocId = current.first
                    )
                }
            }
            if (plan.skipped > 0) {
                message = "已跳过 ${plan.skipped} 项。" + (plan.firstIssue ?: "文件夹和普通文件不会解压。")
            }
            startRequests(requests)
        }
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

    LaunchedEffect(current, refreshKey, sort) {
        loading = true
        val cached = entries.takeIf { loadedKey == refreshKey }
        val result = withContext(Dispatchers.IO) {
            runCatching { (cached ?: SafBrowser.listChildren(context, treeUri, current.first)).sortedWith(sort.order) }
        }
        entries = result.getOrDefault(emptyList())
        if (result.isSuccess) loadedKey = refreshKey
        result.exceptionOrNull()?.let {
            message = "读取目录失败：${it.message ?: it.javaClass.simpleName}"
        }
        selection = selection?.let { selected ->
            FileSelection(selected.items(entries).mapTo(mutableSetOf()) { it.docId })
        }
        loading = false
    }

    // 队列末项失败或用户中途取消时，前面已生成的文件夹也要可见。
    LaunchedEffect(extractState.done, extractState.batchSummary) {
        if (extractState.batchSummary.isNotBlank() ||
            (extractState.done && extractState.outputTreeUri == treeUri)) refreshKey++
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
                            when {
                                selecting && query.isNotBlank() -> "搜索「$query」· ${visibleEntries.size} 项"
                                selecting -> current.second
                                else -> "上一级：${stack[stack.size - 2].second}"
                            },
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (visibleEntries.isNotEmpty() || selecting) {
                    TextButton(
                        onClick = {
                            focus.clearFocus()
                            selection = selection?.toggleAll(visibleEntries) ?: FileSelection()
                            message = null
                        },
                        enabled = !loading && visibleEntries.isNotEmpty()
                    ) {
                        Text(
                            when {
                                !selecting -> "多选"
                                selectedItems.size == visibleEntries.size -> "取消全选"
                                else -> "全选"
                            },
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (!selecting) {
            BrowserTools(
                searching = searching,
                query = query,
                onQuery = { query = it },
                onToggleSearch = {
                    searching = !searching
                    query = ""
                    message = null
                },
                sort = sort,
                onSort = {
                    sort = it
                    preferences.edit().putString("file_sort", it.name).apply()
                },
                onNewFolder = { showNewFolder = true },
                onFindDuplicates = {
                    runOperation("检查重复文件", refresh = false) {
                        duplicates = withContext(Dispatchers.IO) { storage.scan() }
                        if (duplicates.isEmpty()) message = "当前文件夹未发现重复文件。已跳过子目录、空文件和无法核对的项目。"
                    }
                },
                loading = loading
            )
        }

        if (selecting) {
            val hasItems = selectedItems.isNotEmpty() && !loading
            Row(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { extractFromBrowser(selectedItems, batch = true) },
                    enabled = hasItems,
                    contentPadding = PaddingValues(horizontal = 4.dp),
                    modifier = Modifier.weight(1.35f)
                ) { Text(if (extractState.running) "加入队列" else "批量解压", fontWeight = FontWeight.SemiBold) }
                TextButton(
                    onClick = { compressTargets = selectedItems },
                    enabled = hasItems,
                    contentPadding = PaddingValues(horizontal = 2.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("压缩") }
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
                ) { Text("分享") }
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
            val hasSummary = st.batchSummary.isNotBlank()
            val showDone = !hasSummary && st.done && st.outputTreeUri == treeUri && entries.any { it.docId == outDocId }
            val showStatus = when {
                st.running -> true
                hasSummary -> !hideSummary
                else -> showDone || st.error != null || st.stage == "已取消"
            }
            if (!selecting && showStatus) {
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
                                    if (st.running && st.batchTotal > 1) "第 ${st.batchIndex}/${st.batchTotal} 个 · ${st.stage}"
                                    else st.stage,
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
                                } else if (hasSummary) {
                                    TextButton(onClick = { hideSummary = true }) { Text("收起") }
                                }
                            }
                            if (hasSummary) {
                                Text(st.batchSummary, style = MaterialTheme.typography.bodySmall)
                            }
                            if (st.running) {
                                if (st.batchTotal > 1) {
                                    Text(
                                        st.archiveName,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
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
                            if (st.running && !st.paused && st.transferText.isNotBlank()) {
                                Text(st.transferText, style = MaterialTheme.typography.bodySmall)
                            }
                            if (st.running && st.currentFile.isNotEmpty()) {
                                Text(
                                    st.currentFile,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!hasSummary) st.error?.let { err ->
                                Text(
                                    err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            RetryActions(st)
                            if (showDone) {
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
                            if (showDone || hasSummary) ExtractedApkActions(st, onInstallApk)
                            if (st.running) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { ExtractService.togglePause(context) },
                                        enabled = st.canControl,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f).height(38.dp)
                                    ) { Text(if (st.paused) "继续解压" else "暂停解压") }
                                    OutlinedButton(
                                        onClick = { ExtractService.cancel(context) },
                                        enabled = st.canControl,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f).height(38.dp)
                                    ) { Text(if (st.batchTotal > 1) "取消队列" else "取消解压") }
                                }
                            }
                        }
                    }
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
            } else if (visibleEntries.isEmpty()) {
                item {
                    Text(
                        if (entries.isEmpty()) "这个文件夹是空的" else "当前文件夹没有匹配的项目",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(4.dp)
                    )
                }
            }

            items(visibleEntries, key = { it.docId }) { entry ->
                val checked = selection?.ids?.contains(entry.docId) == true
                // 只探测可见候选文件，滚动回来复用本次目录的探测结果。
                if (!entry.isDir && !loading && VolumeResolver.isProbeCandidate(entry.name)) {
                    LaunchedEffect(entry, refreshKey) {
                        if (entry.docId !in probedFormats) {
                            probedFormats[entry.docId] = withContext(Dispatchers.IO) {
                                SafFileRepository.detectMediaArchive(context, SafBrowser.docUri(treeUri, entry.docId), entry.name)
                            }
                        }
                    }
                }
                val detected = probedFormats[entry.docId]
                val apkInfo = if (!entry.isDir && entry.name.endsWith(".apk", true)) {
                    rememberApkDetails(SafBrowser.docUri(treeUri, entry.docId), entry)
                } else null
                val canExtract = !entry.isDir && (detected != null || VolumeResolver.isArchiveName(entry.name))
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
                                focus.clearFocus()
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
                        if (apkInfo?.icon != null) ApkIcon(apkInfo, 42.dp) else Box(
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
                            if (apkInfo != null) {
                                Text(apkInfo.description, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                ApkVersionComparison(apkInfo)
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (selecting) {
                                    if (entry.isDir) "文件夹" else formatFileSize(entry.size)
                                } else if (entry.isDir) "文件夹 · 点击进入"
                                else if (detected != null) "${formatFileSize(entry.size)} · 内含 ${detected.label} 压缩包"
                                else "${formatFileSize(entry.size)} · ${fileHint(entry)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (sort == BrowserSort.TIME && entry.modified > 0) {
                                Text(
                                    remember(entry.modified) { modifiedFormat.format(Date(entry.modified)) },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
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
                                        .clickable { extractFromBrowser(listOf(entry)) }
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

    if (compressTargets.isNotEmpty()) {
        val items = compressTargets
        CompressDialog(items, { compressTargets = emptyList() }) { name, speed, password ->
            compressTargets = emptyList()
            runOperation("压缩") {
                val saved = withContext(Dispatchers.IO) { storage.compress(items, name, speed, password) }
                selection = null
                message = "已在当前文件夹创建 $saved"
            }
        }
    }

    if (duplicates.isNotEmpty()) {
        val groups = duplicates
        DuplicateDialog(groups, { duplicates = emptyList() }) { ids ->
            duplicates = emptyList()
            runOperation("复核并删除重复文件") {
                val removed = withContext(Dispatchers.IO) { storage.remove(groups, ids) }
                clipboard = clipboard.filterNot { it.docId in removed }
                val skipped = ids.size - removed.size
                message = "已删除 ${removed.size} 个重复文件" +
                    if (skipped > 0) "，有 $skipped 项已变化、正在使用或无法删除，已跳过" else ""
            }
        }
    }

    integrityTarget?.let { archive ->
        ZipIntegrityDialog(archive) { integrityTarget = null }
    }

    // 操作菜单
    actionItem?.let { item ->
        val directory = entries
        val inspectable by produceState(false, item, directory) {
            value = withContext(Dispatchers.Default) { canInspectZip(item, directory) }
        }
        AlertDialog(
            onDismissRequest = { actionItem = null },
            title = {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val candidate = VolumeResolver.isProbeCandidate(item.name)
                    if (!item.isDir && (VolumeResolver.isArchiveName(item.name) || candidate)) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                extractFromBrowser(listOf(item))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (candidate && probedFormats[item.docId] == null) "尝试解压" else "解压") }
                    }
                    if (inspectable && !loading) {
                        TextButton(
                            onClick = {
                                actionItem = null
                                integrityTarget = ArchiveFile(item.name, SafBrowser.docUri(treeUri, item.docId),
                                    item.size, ArchiveFormat.ZIP)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("检测完整性") }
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
                        onClick = { actionItem = null; compressTargets = listOf(item) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("压缩为 ZIP") }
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
                        val renamed = withContext(Dispatchers.IO) {
                            SafOperations.rename(context, treeUri, target, n)
                        }
                        clipboard = clipboard.map {
                            if (it.docId == target.docId) renamed else it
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
                        check(SafOperations.delete(context, treeUri, item)) { "文档提供方未能删除此项" }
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
}

@Composable
private fun BrowserTools(
    searching: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    onToggleSearch: () -> Unit,
    sort: BrowserSort,
    onSort: (BrowserSort) -> Unit,
    onNewFolder: () -> Unit,
    onFindDuplicates: () -> Unit,
    loading: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (searching) {
            val requester = remember { FocusRequester() }
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                placeholder = { Text("搜索当前文件夹") },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).focusRequester(requester)
            )
            LaunchedEffect(requester) { requester.requestFocus() }
            TextButton(onClick = onToggleSearch) { Text("取消") }
        } else {
            OutlinedButton(
                onClick = onNewFolder,
                enabled = !loading,
                contentPadding = PaddingValues(horizontal = 12.dp),
                shape = RoundedCornerShape(12.dp)
            ) { Text("新建文件夹") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onFindDuplicates, enabled = !loading) { Text("查重") }
            TextButton(onClick = onToggleSearch) { Text("搜索") }
            Box {
                var expanded by remember { mutableStateOf(false) }
                TextButton(onClick = { expanded = true }) { Text(sort.label) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    BrowserSort.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option.description) },
                            onClick = {
                                expanded = false
                                onSort(option)
                            },
                            modifier = Modifier.semantics { selected = sort == option }
                        )
                    }
                }
            }
        }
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
