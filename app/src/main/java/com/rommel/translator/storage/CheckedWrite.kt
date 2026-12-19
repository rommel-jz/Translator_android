package com.rommel.translator.storage

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32

internal enum class CopyPhase { PREPARE, WRITE, VERIFY, RECHECK, CLEANUP }

internal interface WriteDocuments {
    fun entry(id: String): FileEntry?
    fun input(id: String): InputStream
    fun output(id: String): OutputStream
    fun removeFile(id: String): Boolean
}

/** 记录写入流实际收到的内容。只有读回一致的记录才能作为完整输出。 */
internal data class WriteRecord(val entry: FileEntry, val bytes: Long, val crc: Long) {
    fun matches(
        docs: WriteDocuments, buffer: ByteArray,
        checkActive: () -> Unit = {}, onBytes: (Long) -> Unit = {}
    ): Boolean {
        checkActive()
        if (entry.isDir || entry.size >= 0 && entry.size != bytes || docs.entry(entry.docId) != entry) return false
        val actual = CRC32()
        var count = 0L
        docs.input(entry.docId).use { input ->
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0 || n > bytes - count) return false
                count += n
                actual.update(buffer, 0, n)
                onBytes(count)
            }
        }
        checkActive()
        return count == bytes && actual.value == crc && docs.entry(entry.docId) == entry
    }
}

/** 计入 ZIP 文件头和目录等经由输出流交给存储服务的全部字节。外层负责关闭原始流。 */
private class RecordedOutput(private val stream: OutputStream) : OutputStream() {
    val crc = CRC32()
    var size = 0L
        private set

    override fun write(b: Int) {
        stream.write(b)
        crc.update(b)
        size++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        stream.write(b, off, len)
        crc.update(b, off, len)
        size += len
    }

    override fun flush() = stream.flush()
}

private const val WRITE_CHANGED = "文件写入不完整或已变化，请检查目标目录"

/** 只在写入阶段发生异常时尝试撤回。写完后可由调用方按整批顺序读回。 */
internal suspend fun recordedWrite(
    docs: WriteDocuments, target: FileEntry,
    buffer: ByteArray = ByteArray(64 * 1024),
    progress: (CopyPhase, Long, Long?) -> Unit = { _, _, _ -> },
    write: suspend (OutputStream) -> Unit
): WriteRecord {
    val job = currentCoroutineContext()
    val id = target.docId
    check(!target.isDir && target.size <= 0 && docs.entry(id) == target) { "写入前目标已变化" }
    var recorded: RecordedOutput? = null
    fun snapshot(): WriteRecord? {
        val file = docs.entry(id) ?: return null
        val bytes = recorded?.size ?: 0L
        if (file.isDir || file.docId != id || file.name != target.name || file.mime != target.mime ||
            file.size >= 0 && file.size != bytes) return null
        return WriteRecord(file, bytes, recorded?.crc?.value ?: 0L)
    }

    try {
        job.ensureActive()
        docs.output(id).use { stream ->
            job.ensureActive()
            val out = RecordedOutput(stream)
            recorded = out
            write(out)
        }
    } catch (error: Exception) {
        // 操作可能已经取消。只有仍能核对全部已写字节的普通文件才可撤回。
        runCatching {
            val part = snapshot() ?: return@runCatching
            if (part.entry.size < 0 || part.entry.modified <= 0L ||
                part.bytes == 0L && part.entry != target) return@runCatching
            progress(CopyPhase.CLEANUP, 0L, part.bytes)
            val matches = part.matches(docs, buffer) { progress(CopyPhase.CLEANUP, it, part.bytes) }
            if (matches) docs.removeFile(id)
        }
        throw error
    }
    return checkNotNull(snapshot()) { WRITE_CHANGED }
}

/** 粘贴与压缩立即读回。核对中停止或读取失败时保留已写完的文件。 */
internal suspend fun checkedWrite(
    docs: WriteDocuments, target: FileEntry,
    progress: (CopyPhase, Long, Long?) -> Unit = { _, _, _ -> },
    buffer: ByteArray = ByteArray(64 * 1024),
    onClosed: (FileEntry) -> Unit = {},
    write: suspend (OutputStream) -> Unit
): FileEntry {
    val job = currentCoroutineContext()
    val saved = recordedWrite(docs, target, buffer, progress, write)
    // 在响应回读取消前先向监听登记已关闭的文件。
    if (saved.entry.size == saved.bytes) onClosed(saved.entry)
    progress(CopyPhase.VERIFY, 0L, saved.bytes)
    val matches = saved.matches(docs, buffer, checkActive = { job.ensureActive() }) {
        progress(CopyPhase.VERIFY, it, saved.bytes)
    }
    job.ensureActive()
    check(matches) { WRITE_CHANGED }
    return saved.entry
}
