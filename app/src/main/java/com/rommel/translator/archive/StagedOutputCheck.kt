package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** 一次暂存写回对应一份私有日志。workDir 须在待发布目录之外，调用方用 use 管理。 */
internal class StagedOutputCheck(workDir: File) : AutoCloseable {
    private data class Record(val uri: String, val bytes: Long, val crc: Long, val file: TrackedFile?)

    private val log = File.createTempFile("staged-", ".check", workDir)
    private val frame = CRC32()
    private val writer = try {
        DataOutputStream(CheckedOutputStream(log.outputStream().buffered(), frame))
    } catch (e: IOException) {
        log.delete()
        throw e
    }
    private var writing = true
    private var count = 0
    private var total = 0L

    /** 关闭目标流后登记实际 URI、已写字节数、写入流的 CRC32 和当时的文档快照。 */
    fun record(uri: String, bytes: Long, crc: Long, snapshot: TrackedFile?) {
        check(writing) { "写回校验日志已关闭" }
        require(uri.isNotBlank() && uri.length <= 65_535 && bytes >= 0 && crc in 0L..0xffff_ffffL) {
            "写回记录无效"
        }
        check(count < Int.MAX_VALUE && bytes <= Long.MAX_VALUE - total) { "写回数量或大小超出限制" }
        check(snapshot == null || snapshot.uri == uri && (snapshot.size < 0 || snapshot.size == bytes)) {
            "写入后文档或长度有变化，已保留原包"
        }
        val known = snapshot?.takeIf { it.size >= 0 && it.modified > 0 && it.name.isNotBlank() }
        require(known == null || known.name.length <= 65_535) { "写回文件名过长" }
        // writeUTF/readUTF 限制每个字段最多 65535 字节。每条记录独立校验后才使用其中的 URI。
        writing = false
        frame.reset()
        writer.writeUTF(uri)
        writer.writeLong(bytes)
        writer.writeInt(crc.toInt())
        writer.writeLong(known?.modified ?: 0L)
        if (known != null) writer.writeUTF(known.name)
        writer.writeInt(frame.value.toInt())
        count++
        total += bytes
        writing = true
    }

    private fun readRecord(input: DataInputStream, checksum: CRC32): Record {
        try {
            checksum.reset()
            val uri = input.readUTF()
            val bytes = input.readLong()
            val crc = input.readInt().toLong() and 0xffff_ffffL
            val modified = input.readLong()
            val file = if (modified == 0L) null else TrackedFile(uri, input.readUTF(), bytes, modified)
            val expected = checksum.value.toInt()
            check(input.readInt() == expected && bytes >= 0 && modified >= 0 && uri.isNotBlank()) {
                "写回校验日志损坏，已保留原包"
            }
            return Record(uri, bytes, crc, file)
        } catch (e: IOException) {
            throw IllegalStateException("无法完整读取写回校验日志，已保留原包", e)
        }
    }

    private fun scan(checkActive: () -> Unit, visit: (Record) -> Unit) {
        val checksum = CRC32()
        DataInputStream(CheckedInputStream(log.inputStream().buffered(), checksum)).use { input ->
            var bytes = 0L
            repeat(count) {
                checkActive()
                val record = readRecord(input, checksum)
                check(record.bytes <= total - bytes) { "写回校验长度异常，已保留原包" }
                bytes += record.bytes
                visit(record)
            }
            check(bytes == total && input.read() == -1) { "写回校验日志异常，已保留原包" }
        }
    }

    /**
     * fileCount 与 totalBytes 来自写回前的暂存目录扫描，仅统计普通文件。
     * open 负责打开目标流，snapshot 按 URI 复核文档。onBytes 报告全批实际读回字节和预期总量。
     * onVerified 仅登记核实过的文件，不能在回调中删除原包。返回 true 后仍须另行检查目录。
     * 缺少初始元数据或无法打开时返回 false。读流、内容或已知快照异常时停止，取消照常传播。
     */
    fun verify(
        fileCount: Int, totalBytes: Long,
        snapshot: (String) -> TrackedFile?,
        open: (String) -> InputStream?,
        checkActive: () -> Unit = {},
        beforeMetadata: () -> Unit = {},
        onRecheck: () -> Unit = {},
        onVerified: (TrackedFile) -> Unit = {},
        onBytes: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        check(writing) { "写回校验日志已关闭" }
        writing = false
        writer.close()
        check(count == fileCount && total == totalBytes) { "写回清单与暂存目录不符，已保留原包" }
        checkActive()
        val buffer = ByteArray(64 * 1024)
        val crc = CRC32()
        var checked = 0L
        var allOpened = true
        var allKnown = true
        onBytes(0L, total)
        fun readBack(record: Record, report: Boolean): Boolean {
            val name = record.file?.name?.let { "（$it）" }.orEmpty()
            val stream = try {
                open(record.uri)
            } catch (e: IllegalArgumentException) {
                // 系统本地存储对已移走的文档也可能抛出参数异常，原始异常包含完整路径。
                throw IllegalStateException("输出文件${name}已变化或无法核对，已保留原包", e)
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            if (stream == null) return false
            crc.reset()
            var read = 0L
            stream.use { input ->
                while (true) {
                    checkActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n > 0 && n <= record.bytes - read) { "读回输出文件${name}时长度异常，已保留原包" }
                    crc.update(buffer, 0, n)
                    read += n
                    if (report) {
                        checked += n
                        onBytes(checked, total)
                    }
                }
            }
            check(read == record.bytes && crc.value == record.crc) { "输出文件${name}内容不一致，已保留原包" }
            return true
        }
        scan(checkActive) { record ->
            if (!readBack(record, report = true)) allOpened = false
        }
        checkActive()
        beforeMetadata()
        var retries = 0
        // 复查前面的文件是否在读回后续文件时被移走。无法全部打开时禁止登记整批，避免维护跳过列表。
        scan(checkActive) { record ->
            val file = record.file
            if (file == null) {
                allKnown = false
            } else {
                val current = snapshot(file.uri)
                val changed = "输出文件（${file.name}）已变化或无法核对，已保留原包"
                if (current != file) {
                    // 本地卷可能在写流关闭几秒后才更新修改时间。重新核对内容，但不能把新快照用于清理。
                    if (current != null && current.modified > 0 && current.copy(modified = file.modified) == file) {
                        checkActive()
                        onRecheck()
                        check(readBack(record, report = false) && snapshot(file.uri) == current) { changed }
                        allKnown = false
                        return@scan
                    }
                    // 暂时缺项时只接受重新取得原快照且二次读回一致的文件。
                    val incomplete = current == null || current.uri == file.uri && current.name == file.name &&
                        (current.size < 0 || current.size == file.size) &&
                        (current.modified <= 0 || current.modified == file.modified)
                    check(incomplete) {
                        val field = when {
                            current?.uri != file.uri || current.name != file.name -> "名称或位置"
                            current.size >= 0 && current.size != file.size -> "大小"
                            else -> "修改时间"
                        }
                        "输出文件（${file.name}）的${field}已变化，已保留原包"
                    }
                    check(retries < 3) { changed }
                    retries++
                    checkActive()
                    Thread.sleep(60)
                    checkActive()
                    onRecheck()
                    check(snapshot(file.uri) == file && readBack(record, report = false) &&
                        snapshot(file.uri) == file) { changed }
                }
                checkActive()
                if (allOpened) onVerified(file)
            }
        }
        checkActive()
        return allOpened && allKnown
    }

    override fun close() {
        writing = false
        try {
            writer.close()
        } finally {
            log.delete()
        }
    }
}
