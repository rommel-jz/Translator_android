package com.rommel.translator.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException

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
    internal fun currentEntry(
        context: Context, treeUri: Uri, docId: String, rejectPartial: Boolean = false
    ): FileEntry? = try {
        queryEntries(context, docUri(treeUri, docId), requireComplete = true, rejectPartial = rejectPartial)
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
