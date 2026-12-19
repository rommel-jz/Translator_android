package com.rommel.translator.ui

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream
import java.util.zip.CRC32

internal enum class CopyPhase { PREPARE, WRITE, VERIFY, RECHECK, CLEANUP }
internal data class CopyProgress(
    val phase: CopyPhase, val path: String, val completed: Int, val bytes: Long = 0, val total: Long? = null
)

/** 只计入实际交给存储服务的字节，包括 ZIP 的文件头和目录。外层负责关闭原始流。 */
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

/** 对文件副本和新建 ZIP 使用相同的写入保护。路径可复用，失败时不能直接删除该路径。 */
internal suspend fun checkedWrite(
    docs: PasteDocuments, target: FileEntry,
    progress: (CopyPhase, Long, Long?) -> Unit = { _, _, _ -> },
    buffer: ByteArray = ByteArray(64 * 1024),
    onClosed: (FileEntry) -> Unit = {},
    write: suspend (OutputStream) -> Unit
): FileEntry {
    val job = currentCoroutineContext()
    val id = target.docId
    check(!target.isDir && target.size <= 0 && docs.entry(id) == target) { "写入前目标已变化" }
    var recorded: RecordedOutput? = null
    fun matches(file: FileEntry, phase: CopyPhase): Boolean {
        if (file.isDir || file.docId != id || file.name != target.name || file.mime != target.mime) return false
        val output = recorded
        val expected = output?.size ?: 0L
        if (file.size >= 0 && file.size != expected) return false
        if (phase == CopyPhase.CLEANUP && (file.size < 0 || expected == 0L && file != target)) return false
        // 关闭时先向监听登记匹配的元数据。回读取消时仍会保留已关闭的文件。
        if (phase == CopyPhase.VERIFY && file.size == expected) onClosed(file)
        progress(phase, 0L, expected)
        var bytes = 0L
        val crc = CRC32()
        docs.input(id).use { input ->
            while (true) {
                if (phase == CopyPhase.VERIFY) job.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0 || n > expected - bytes) return false
                bytes += n
                crc.update(buffer, 0, n)
                progress(phase, bytes, expected)
            }
        }
        return bytes == expected && crc.value == (output?.crc?.value ?: 0L) && docs.entry(id) == file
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
        // 可能已经取消。撤回前仍须读完整个前缀并检查元数据，不能确认则保留用户文件。
        runCatching {
            val file = docs.entry(id)
            if (file != null && matches(file, CopyPhase.CLEANUP)) docs.removeFile(id)
        }
        throw error
    }
    val saved = docs.entry(id)
    check(saved != null && matches(saved, CopyPhase.VERIFY)) { "文件写入不完整或已变化，请检查目标目录" }
    job.ensureActive()
    return saved
}
