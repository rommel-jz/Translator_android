package com.rommel.translator.archive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.rommel.translator.IncomingFile
import com.rommel.translator.storage.FileEntry
import com.rommel.translator.storage.OutputFolder
import com.rommel.translator.storage.SafTree
import com.rommel.translator.storage.recordedWrite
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
        val directories: List<Uri>,
        val verified: Boolean = true
    )

    internal suspend fun publishToTree(
        context: Context,
        sourceDir: File,
        workDir: File,
        treeUri: Uri,
        folderName: String,
        parentDocId: String?,
        protectedIds: Set<String>,
        onFileWritten: (TrackedFile, File) -> Unit,
        onVerified: (TrackedFile) -> Unit,
        onDirectoryCreated: (String, Uri) -> Unit,
        checkActive: () -> Unit,
        onWriteBytes: (Long, Long) -> Unit,
        onReadBytes: (Long, Long) -> Unit,
        onProgress: (String, Int) -> Unit
    ): Published {
        val resolver = context.contentResolver
        val docs = SafTree(context, treeUri)
        val rootId = parentDocId?.takeIf { it.isNotBlank() } ?: DocumentsContract.getTreeDocumentId(treeUri)
        fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
        val items = sourceDir.walkTopDown().onFail { _, error -> throw error }.drop(1)
        val releaseStaging = sourceDir.absoluteFile == File(context.cacheDir, "extract_out").absoluteFile
        var largest = 0L
        var expectedEntries = 0
        var files = 0
        val total = items.sumOf {
            checkActive()
            expectedEntries++
            if (it.isDirectory) return@sumOf 0L
            files++
            val length = it.length()
            largest = maxOf(largest, length)
            length
        }
        // 同一存储卷上边写边释放私有暂存，额外空间只需容纳最大的一个文件。
        val incremental = releaseStaging && StorageCheck.isPrimary(treeUri)
        StorageCheck.checkOutput(context, treeUri, if (incremental) largest else total)
        val root = OutputFolder(docs, rootId, protectedIds).create(folderName, directory = true)
        val outUri = uri(root.docId)
        onDirectoryCreated(root.name, outUri)
        val folders = hashMapOf<String, OutputFolder>()
        fun children(parent: FileEntry) = folders.getOrPut(parent.docId) {
            OutputFolder(docs, parent.docId, protectedIds)
        }
        val buffer = ByteArray(64 * 1024)
        var written = 0L
        var count = 0
        fun progress(value: Long) = ((value.toDouble() / total.coerceAtLeast(1)) * 9).toInt().coerceIn(0, 9)
        return StagedOutputCheck(workDir).use { log ->
            onProgress("写入输出目录", 80)
            val dirs = writeOutputTree(sourceDir, root, { parent, name ->
                checkActive()
                children(parent).create(name, directory = true).also {
                    onDirectoryCreated(root.name, uri(it.docId))
                }
            }, onLeave = { folders.remove(it.docId) }) { parent, file ->
                checkActive()
                val expected = file.length()
                val target = children(parent).create(file.name)
                val saved = recordedWrite(docs, target, buffer) { output ->
                    file.inputStream().use { input ->
                        copyOutput(input, output, expected, buffer) { bytes ->
                            onWriteBytes(written + bytes, total)
                            onProgress("写入输出目录", 80 + progress(written + bytes))
                        }
                    }
                }
                val path = uri(saved.entry.docId).toString()
                val snapshot = saved.entry.takeIf { it.size == saved.bytes && it.modified > 0L }?.let {
                    TrackedFile(path, it.name, it.size, it.modified)
                }
                log.record(path, saved.bytes, saved.crc, snapshot)
                if (snapshot != null) onFileWritten(snapshot, file)
                written += saved.bytes
                if (releaseStaging && !file.delete() && incremental) {
                    StorageCheck.checkOutput(context, treeUri, minOf(largest, total - written))
                }
                count++
            }
            check(expectedEntries > 0 && dirs.size - 1 + count == expectedEntries && written == total) {
                "输出文件或目录写入不完整"
            }
            onProgress("读回核对输出", 90)
            val verified = log.verify(files, total,
                snapshot = { path ->
                    docs.entry(DocumentsContract.getDocumentId(Uri.parse(path)))?.takeUnless { it.isDir }?.let {
                        TrackedFile(path, it.name, it.size, it.modified)
                    }
                },
                open = { resolver.openInputStream(Uri.parse(it)) },
                checkActive = checkActive, onVerified = onVerified,
                onRecheck = { onProgress("再次核对输出", 99) },
                beforeMetadata = {
                    onProgress("复查输出目录", 99)
                    for (dir in dirs) {
                        checkActive()
                        val now = docs.entry(dir.docId)
                        check(now != null && now.isDir && now.name == dir.name) { "输出目录已变化，已保留原包" }
                    }
                },
                onBytes = { bytes, size ->
                    onReadBytes(bytes, size)
                    onProgress("读回核对输出", 90 + progress(bytes))
                }
            )
            Published(outUri, root.name, dirs.map { uri(it.docId) }, verified)
        }
    }

    suspend fun saveIncoming(context: Context, treeUri: Uri, files: List<IncomingFile>) =
        saveIncomingCopies(context, treeUri, files)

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
