package com.rommel.translator.archive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.rommel.translator.IncomingFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/** 用 SAF 目录树列举其中的压缩包（分卷自动聚合） */
object SafFileRepository {

    private val probeSlot = Semaphore(1)

    suspend fun listArchiveFiles(context: Context, treeUri: Uri): List<ArchiveFile> {
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE
        )
        val raw = ArrayList<ArchiveFile>()
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = cursor.getString(1) ?: continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0) ?: continue)
                val format = when {
                    VolumeResolver.isProbeCandidate(name) -> detectMediaArchive(context, uri, name) ?: continue
                    VolumeResolver.isArchiveName(name) -> ArchiveFormat.UNKNOWN
                    else -> continue
                }
                raw.add(ArchiveFile(name, uri, cursor.getLong(3), format))
            }
        }
        return VolumeResolver.groupFiles(raw)
    }

    /** 同时只探测一个文件。云端或管道文件无法随机读取时，文件页仍提供手动尝试解压。 */
    suspend fun detectMediaArchive(context: Context, uri: Uri, name: String? = null): ArchiveFormat? = probeSlot.withPermit {
        try {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withPermit null
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                MediaArchiveDetector.detect(it.channel, name)?.format
            }
        } catch (_: Exception) {
            null
        }
    }

    fun folderName(context: Context, treeUri: Uri): String =
        DocumentFile.fromTreeUri(context, treeUri)?.name ?: treeUri.toString()

    /** 尽量显示可读的文件夹名：某些文件管理器把文件夹名返回成一串哈希 ID，此时从 URI 中还原路径 */
    fun folderDisplayName(context: Context, treeUri: Uri): String {
        val docName = runCatching {
            DocumentFile.fromTreeUri(context, treeUri)?.name
        }.getOrNull().orEmpty()
        val decoded = runCatching { Uri.decode(treeUri.lastPathSegment.orEmpty()) }.getOrDefault("")
        val pathName = decoded.substringAfter(':', decoded).trim('/')
        val looksLikeHash = docName.matches(Regex("^[0-9a-fA-F]{16,}$"))
        return when {
            docName.isNotBlank() && !looksLikeHash -> docName
            pathName.isNotBlank() -> pathName
            docName.isNotBlank() -> docName
            else -> treeUri.toString()
        }
    }
}

/** 把解压到应用私有目录的结果复制到用户通过 SAF 选择的输出目录 */
object SafOutput {
    data class Published(
        val uri: Uri,
        val title: String,
        val directories: List<Uri>
    )

    fun publishToTree(
        context: Context,
        sourceDir: File,
        treeUri: Uri,
        folderName: String,
        parentDocId: String? = null,
        onFileWritten: ((Uri, Long, File) -> Unit)? = null,
        onBytes: ((Long, Long) -> Unit)? = null,
        onDirectoryCreated: (String, Uri) -> Unit = { _, _ -> },
        onIncompleteFile: (Uri) -> Unit = {},
        onProgress: (Int) -> Unit
    ): Published {
        val resolver = context.contentResolver
        val rootDocId = parentDocId?.takeIf { it.isNotBlank() }
            ?: DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

        val items = sourceDir.walkTopDown().onFail { _, error -> throw error }.drop(1)
        val releaseStaging = sourceDir.absoluteFile == File(context.cacheDir, "extract_out").absoluteFile
        var largest = 0L
        var expectedEntries = 0
        val total = items.sumOf {
            expectedEntries++
            if (it.isDirectory) return@sumOf 0L
            val length = it.length()
            largest = maxOf(largest, length)
            length
        }
        // 同一存储卷上边写边释放私有暂存，额外空间只需容纳最大的一个文件。
        val incremental = releaseStaging && StorageCheck.isPrimary(treeUri)
        StorageCheck.checkOutput(context, treeUri, if (incremental) largest else total)

        // 始终新建输出目录。即使关闭两项自动清理，也不复用上次的同名文件。
        val title = availableName(childNames(resolver, treeUri, rootDocId), folderName, true)
        fun createFolder(parent: Uri, name: String): Uri =
            create(resolver, parent, name, directory = true).also { onDirectoryCreated(title, it) }
        val outDocUri = createFolder(parentDocUri, title)
        val buffer = ByteArray(64 * 1024)
        var written = 0L
        var count = 0
        val dirs = writeOutputTree(sourceDir, outDocUri, { parent, name ->
            onProgress((written * 100 / total.coerceAtLeast(1L)).coerceAtMost(99).toInt())
            createFolder(parent, name)
        }) { parent, file ->
            val expected = file.length()
            val target = create(resolver, parent, file.name)
            try {
                val output = resolver.openOutputStream(target, "wt") ?: error("无法写入文件：${file.name}")
                output.use { out ->
                    file.inputStream().use { input ->
                        copyOutput(input, out, expected, buffer) { bytes ->
                            onBytes?.invoke(written + bytes, total)
                            onProgress(((written + bytes) * 100 / total.coerceAtLeast(1L)).coerceAtMost(99).toInt())
                        }
                    }
                }
            } catch (e: Exception) {
                // 仅撤回本次刚创建且未写完的文件。
                if (!CleanupDocuments.delete(context, target)) onIncompleteFile(target)
                throw e
            }
            onFileWritten?.invoke(target, expected, file)
            written += expected
            // 仅释放本次私有工作文件。原包、分卷仍由独立的清理规则控制。
            if (releaseStaging && !file.delete() && incremental) {
                StorageCheck.checkOutput(context, treeUri, minOf(largest, total - written))
            }
            count++
            if (expected == 0L) onProgress((written * 100 / total.coerceAtLeast(1L)).coerceAtMost(99).toInt())
        }
        check(expectedEntries > 0 && dirs.size - 1 + count == expectedEntries && written == total) {
            "输出文件或目录写入不完整"
        }
        onProgress(100)
        return Published(outDocUri, title, dirs)
    }

    /** 外部文件也可能来自当前保存目录，必须先选新名字再打开写入流。 */
    suspend fun saveIncoming(context: Context, treeUri: Uri, files: List<IncomingFile>) {
        val resolver = context.contentResolver
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, root)
        val names = childNames(resolver, treeUri, root)
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val name = availableName(names, file.name, false)
            val input = resolver.openInputStream(file.uri) ?: error("无法读取文件：$name")
            input.use { source ->
                val target = create(resolver, parent, name)
                try {
                    val output = resolver.openOutputStream(target, "wt") ?: error("无法写入文件：$name")
                    output.use { source.copyTo(it) }
                    names.add(name)
                } catch (e: Exception) {
                    CleanupDocuments.delete(context, target)
                    throw e
                }
            }
        }
    }

    private fun create(resolver: ContentResolver, parent: Uri, name: String, directory: Boolean = false): Uri =
        DocumentsContract.createDocument(
            resolver, parent, if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream", name
        ) ?: error("无法创建：$name")

    internal fun childNames(resolver: ContentResolver, tree: Uri, parentId: String): MutableSet<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val column = DocumentsContract.Document.COLUMN_DISPLAY_NAME
        val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val cursor = resolver.query(children, arrayOf(column), null, null, null) ?: error("无法访问输出目录")
        cursor.use {
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) || it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
                error("无法完整读取输出目录，请稍后重试")
            }
            while (it.moveToNext()) it.getString(0)?.let(names::add)
        }
        return names
    }
}
