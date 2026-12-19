package com.rommel.translator.archive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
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
                    VolumeResolver.isMediaName(name) -> detectMediaArchive(context, uri) ?: continue
                    VolumeResolver.isArchiveName(name) -> ArchiveFormat.UNKNOWN
                    else -> continue
                }
                raw.add(ArchiveFile(name, uri, cursor.getLong(3), format))
            }
        }
        return VolumeResolver.groupFiles(raw)
    }

    /** 同时只打开一个媒体文件。云端或管道文件无法随机读取时，文件页仍提供手动尝试解压。 */
    suspend fun detectMediaArchive(context: Context, uri: Uri): ArchiveFormat? = probeSlot.withPermit {
        try {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withPermit null
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                MediaArchiveDetector.detect(it.channel)?.format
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
        onFileWritten: ((Uri, Long) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ): Published {
        val resolver = context.contentResolver
        val rootDocId = parentDocId?.takeIf { it.isNotBlank() }
            ?: DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

        val keepSeparate = onFileWritten != null
        // 自动清理的任务独占一个新目录，避免覆盖或接管同名目录中的旧文件。
        var title = folderName
        var existing = findChild(resolver, treeUri, rootDocId, title)
        var suffix = 1
        while (keepSeparate && existing != null) {
            title = "$folderName (${suffix++})"
            existing = findChild(resolver, treeUri, rootDocId, title)
        }
        val createdDirs = mutableListOf<Uri>()
        val outDocUri = if (existing != null && existing.isDirectory) {
            existing.uri
        } else {
            DocumentsContract.createDocument(
                resolver, parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, title
            ) ?: throw IllegalStateException("无法在输出目录创建文件夹：$title")
        }
        if (keepSeparate) createdDirs.add(outDocUri)
        val outDirId = DocumentsContract.getDocumentId(outDocUri)

        val files = sourceDir.walkTopDown().filter { it.isFile }
        val total = files.count().coerceAtLeast(1)
        files.forEachIndexed { idx, f ->
            val rel = f.relativeTo(sourceDir).path.replace('\\', '/')
            val docUri = ensureChild(resolver, treeUri, outDirId, rel, if (keepSeparate) createdDirs else null)
            val copied = resolver.openOutputStream(docUri, "wt")?.use { os ->
                f.inputStream().use { it.copyTo(os) }
            } ?: throw IllegalStateException("无法写入文件：$rel")
            if (copied != f.length()) throw IllegalStateException("文件写入不完整：$rel")
            onFileWritten?.invoke(docUri, copied)
            onProgress((idx + 1) * 100 / total)
        }
        return Published(outDocUri, title, createdDirs)
    }

    private data class ChildRef(val uri: Uri, val docId: String, val isDirectory: Boolean)

    private fun findChild(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        name: String
    ): ChildRef? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val docName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else continue
                if (docName != name) continue
                val docId = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getString(idIdx) else continue
                val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else ""
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                return ChildRef(uri, docId, mime == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
        return null
    }

    private fun ensureChild(
        resolver: ContentResolver,
        treeUri: Uri,
        outDirId: String,
        relPath: String,
        createdDirs: MutableList<Uri>?
    ): Uri {
        val parts = relPath.split('/').filter { it.isNotEmpty() }
        var curDocId = outDirId
        for (i in 0 until parts.size - 1) {
            val dirName = parts[i]
            val existing = findChild(resolver, treeUri, curDocId, dirName)
            curDocId = if (existing != null && existing.isDirectory) {
                existing.docId
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, curDocId)
                val created = DocumentsContract.createDocument(
                    resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName
                ) ?: throw IllegalStateException("无法创建目录：$dirName")
                createdDirs?.add(created)
                DocumentsContract.getDocumentId(created)
            }
        }
        val fileName = parts.last()
        if (createdDirs == null) {
            val existingFile = findChild(resolver, treeUri, curDocId, fileName)
            if (existingFile != null && !existingFile.isDirectory) return existingFile.uri
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, curDocId)
        return DocumentsContract.createDocument(
            resolver, parentUri, "application/octet-stream", fileName
        ) ?: throw IllegalStateException("无法创建文件：$fileName")
    }
}
