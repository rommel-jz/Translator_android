package com.rommel.translator.archive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream

/** 用 SAF 目录树列举其中的压缩包（分卷自动聚合） */
object SafFileRepository {

    fun listArchiveFiles(context: Context, treeUri: Uri): List<ArchiveFile> {
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val raw = tree.listFiles().mapNotNull { doc ->
            val name = doc.name ?: return@mapNotNull null
            if (!doc.isFile) return@mapNotNull null
            val size = doc.length()
            val isArchive = VolumeResolver.isArchiveName(name)
            val isDisguised = !isArchive &&
                VolumeResolver.isVideoLikeName(name) &&
                hasAppendedZip(context, doc.uri, size)
            if (!isArchive && !isDisguised) return@mapNotNull null
            ArchiveFile(
                name = name,
                uri = doc.uri,
                size = size,
                format = ArchiveFormat.UNKNOWN
            )
        }
        return VolumeResolver.groupFiles(raw)
    }

    /** 检测视频等文件末尾是否拼接了 ZIP（MP4 + ZIP 伪装包，支持 Zip64 / locator） */
    private fun hasAppendedZip(context: Context, uri: Uri, size: Long): Boolean {
        if (size < 22) return false
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val channel = fis.channel
                    val readAt: (Long, Int) -> ByteArray = { offset, len ->
                        val buf = ByteArray(len)
                        val bb = java.nio.ByteBuffer.wrap(buf)
                        channel.position(offset)
                        var total = 0
                        while (bb.hasRemaining()) {
                            val n = channel.read(bb)
                            if (n <= 0) break
                            total += n
                        }
                        if (total == len) buf else buf.copyOf(total)
                    }
                    // 与解压/预览共用同一套 ZIP 偏移分析（含 Zip64、尾部附加数据）
                    ArchiveExtractor.findZipLayout(size, readAt) != null
                }
            } ?: false
        } catch (_: Exception) {
            false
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

    fun publishToTree(
        context: Context,
        sourceDir: File,
        treeUri: Uri,
        folderName: String,
        parentDocId: String? = null,
        onProgress: (Int) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val rootDocId = parentDocId?.takeIf { it.isNotBlank() }
            ?: DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

        val existing = findChild(resolver, treeUri, rootDocId, folderName)
        val outDocUri = if (existing != null && existing.isDirectory) {
            existing.uri
        } else {
            DocumentsContract.createDocument(
                resolver, parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, folderName
            ) ?: throw IllegalStateException("无法在输出目录创建文件夹：$folderName")
        }
        val outDirId = DocumentsContract.getDocumentId(outDocUri)

        val files = sourceDir.walkTopDown().filter { it.isFile }.toList()
        val total = files.size.coerceAtLeast(1)
        files.forEachIndexed { idx, f ->
            val rel = f.relativeTo(sourceDir).path.replace('\\', '/')
            val docUri = ensureChild(resolver, treeUri, outDirId, rel)
            val ok = resolver.openOutputStream(docUri, "wt")?.use { os ->
                f.inputStream().use { it.copyTo(os) }
                true
            } ?: false
            if (!ok) throw IllegalStateException("无法写入文件：$rel")
            onProgress((idx + 1) * 100 / total)
        }
        return outDocUri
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
        relPath: String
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
                DocumentsContract.getDocumentId(created)
            }
        }
        val fileName = parts.last()
        val existingFile = findChild(resolver, treeUri, curDocId, fileName)
        if (existingFile != null && !existingFile.isDirectory) return existingFile.uri
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, curDocId)
        return DocumentsContract.createDocument(
            resolver, parentUri, "application/octet-stream", fileName
        ) ?: throw IllegalStateException("无法创建文件：$fileName")
    }
}
