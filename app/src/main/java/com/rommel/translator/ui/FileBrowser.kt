package com.rommel.translator.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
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

@Composable
fun FileBrowserScreen(
    treeUri: Uri,
    startDocId: String,
    startTitle: String,
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stack by remember { mutableStateOf(listOf(startDocId to startTitle)) }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var textView by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }

    val current = stack.last()

    LaunchedEffect(current) {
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
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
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
                        Text(
                            "›",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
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
