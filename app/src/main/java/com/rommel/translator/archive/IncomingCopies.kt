package com.rommel.translator.archive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.rommel.translator.IncomingFile
import com.rommel.translator.storage.FileEntry
import com.rommel.translator.storage.OutputFolder
import com.rommel.translator.storage.SafTree
import com.rommel.translator.storage.WriteDocuments
import com.rommel.translator.storage.recordedWrite
import com.rommel.translator.watch.ManualZipOutputs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream

/** 分享的来源可能就在保存目录中，也可能来自同一提供方的另一棵授权树。 */
internal suspend fun saveIncomingCopies(context: Context, treeUri: Uri, files: List<IncomingFile>): Boolean {
    val resolver = context.contentResolver
    val docs = SafTree(context, treeUri)
    val sources = files.mapNotNullTo(hashSetOf()) { file ->
        if (file.uri.authority != treeUri.authority) return@mapNotNullTo null
        try {
            DocumentsContract.getDocumentId(file.uri)
        } catch (_: IllegalArgumentException) {
            null // 普通分享 URI 不一定是 SAF 文档。
        }
    }
    val folder = OutputFolder(docs, DocumentsContract.getTreeDocumentId(treeUri), sources)
    val job = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    var verified = true
    for (file in files) {
        job.ensureActive()
        val expected = resolver.incomingSize(file.uri)
        val input = resolver.openInputStream(file.uri) ?: error("无法读取文件：${file.name}")
        input.use { source ->
            job.ensureActive()
            val target = folder.create(file.name)
            ManualZipOutputs.writing(treeUri.authority, target.docId) {
                if (!copyIncomingFile(docs, target, source, expected, buffer)) verified = false
            }
        }
    }
    return verified
}

private fun ContentResolver.incomingSize(uri: Uri): Long? = try {
    query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (index < 0 || !cursor.moveToFirst() || cursor.isNull(index)) null
        else cursor.getLong(index).takeIf { it >= 0 }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null // 部分分享来源只能提供一次性读取流。
}

private class CannotOpenCopy(cause: Exception) : IOException(cause)

/** 仅打开回读流失败时允许保留未核对的副本。流已打开后的读错、截断或内容变化都要报错。 */
internal suspend fun copyIncomingFile(
    docs: WriteDocuments, target: FileEntry, input: InputStream, expected: Long?, buffer: ByteArray
): Boolean {
    val job = currentCoroutineContext()
    val record = recordedWrite(docs, target, buffer) { output ->
        copyOutput(input, output, expected, buffer) { job.ensureActive() }
    }
    val reader = object : WriteDocuments by docs {
        override fun input(id: String): InputStream = try {
            docs.input(id)
        } catch (e: IOException) {
            throw CannotOpenCopy(e)
        } catch (e: SecurityException) {
            throw CannotOpenCopy(e)
        }
    }
    val message = "保存的文件不完整或已变化：${target.name}"
    try {
        check(record.matches(reader, buffer, checkActive = { job.ensureActive() })) { message }
    } catch (_: CannotOpenCopy) {
        job.ensureActive()
        check(docs.entry(target.docId) == record.entry) { message }
        return false
    }
    job.ensureActive()
    return true
}
