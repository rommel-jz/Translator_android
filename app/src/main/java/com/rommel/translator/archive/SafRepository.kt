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

    /** 检测视频等文件末尾是否拼接了 ZIP（MP4 + ZIP 伪装包） */
    private fun hasAppendedZip(context: Context, uri: Uri, size: Long): Boolean {
        if (size < 22) return false
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val tailLen = minOf(size, 65557L).toInt()
                    val tail = ByteArray(tailLen)
                    fis.channel.position(size - tailLen)
                    var off = 0
                    while (off < tailLen) {
                        val n = fis.read(tail, off, tailLen - off)
                        if (n < 0) break
                        off += n
                    }
                    if (off < 22) return false
                    var eocd = -1
                    for (i in off - 22 downTo 0) {
                        if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                            tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                        ) {
                            eocd = i
                            break
                        }
                    }
                    if (eocd < 0) return false
                    fun u32(o: Int): Long =
                        (tail[o].toLong() and 0xFF) or
                            ((tail[o + 1].toLong() and 0xFF) shl 8) or
                            ((tail[o + 2].toLong() and 0xFF) shl 16) or
                            ((tail[o + 3].toLong() and 0xFF) shl 24)
                    val cdSize = u32(eocd + 12)
                    val cdOffset = u32(eocd + 16)
                    if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) return false
                    val eocdAbs = size - tailLen + eocd
                    val cdActual = eocdAbs - cdSize
                    if (cdActual <= 0) return false
                    val shift = cdActual - cdOffset
                    if (shift <= 0) return false
                    fis.channel.position(shift)
                    val sig = ByteArray(4)
                    var s = 0
                    while (s < 4) {
                        val n = fis.read(sig, s, 4 - s)
                        if (n < 0) break
                        s += n
                    }
                    s == 4 &&
                        sig[0] == 0x50.toByte() && sig[1] == 0x4B.toByte() &&
                        sig[2] == 0x03.toByte() && sig[3] == 0x04.toByte()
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
