package com.rommel.translator.archive

import org.apache.commons.compress.archivers.zip.ZipEightByteInteger
import org.apache.commons.compress.archivers.zip.ZipLong
import org.apache.commons.compress.archivers.zip.ZipShort
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.util.zip.CRC32

/** 逐个读取中央目录，避免为几十万个条目同时构建 ZIP 文件头和名称索引。 */
internal object ZipCentralDirectory {
    private const val HEADER_SIZE = 46
    private const val ZIP64_VALUE = 0xffff_ffffL

    class Entry(
        val rawName: ByteArray,
        private val unicodeName: String?,
        private val flags: Int,
        val isDirectory: Boolean,
        val method: Int,
        val size: Long,
        val compressedSize: Long,
        val crc: Long,
        val offset: Long,
        val ordinary: Boolean
    ) {
        val encrypted get() = flags and 1 != 0
        val hasDataDescriptor get() = flags and 8 != 0
        val needsCharset get() = flags and 0x800 == 0 && unicodeName == null

        fun name(charset: Charset?): String = unicodeName
            ?: String(rawName, if (needsCharset && charset != null) charset else Charsets.UTF_8)
    }

    /** 编码采样可返回 false 提前结束。遍历完整目录时要求条目数与字节数都匹配。 */
    fun visit(file: File, layout: ArchiveExtractor.ZipLayout, visitor: (Entry) -> Boolean) {
        file.inputStream().use { visit(it.channel, layout, visitor) }
    }

    /** 通道由调用方持有，文件名采样与目录统计可复用同一份只读文档。 */
    fun visit(channel: FileChannel, layout: ArchiveExtractor.ZipLayout, visitor: (Entry) -> Boolean) {
        var remaining = layout.centralSize
        var count = 0L
        val header = ByteArray(HEADER_SIZE)
        channel.position(layout.centralOffset)
        val input = DataInputStream(Channels.newInputStream(channel).buffered(64 * 1024))
        while (remaining > 0) {
            if (remaining < HEADER_SIZE || count >= layout.entryCount) invalid()
            input.readFully(header)
            if (ZipLong.getValue(header) != 0x02014b50L) invalid()
            val nameLength = ZipShort.getValue(header, 28)
            val extraLength = ZipShort.getValue(header, 30)
            val commentLength = ZipShort.getValue(header, 32)
            remaining -= HEADER_SIZE + nameLength + extraLength + commentLength
            if (nameLength == 0 || remaining < 0) invalid()
            val name = ByteArray(nameLength).also(input::readFully)
            val extra = ByteArray(extraLength).also(input::readFully)
            if (input.skipBytes(commentLength) != commentLength) invalid()
            val entry = parse(header, name, extra, layout)
            if (!visitor(entry)) return
            count++
        }
        if (count != layout.entryCount) invalid()
    }

    private fun parse(
        header: ByteArray, name: ByteArray, extra: ByteArray, layout: ArchiveExtractor.ZipLayout
    ): Entry {
        val flags = ZipShort.getValue(header, 8)
        var compressed = ZipLong.getValue(header, 20)
        var size = ZipLong.getValue(header, 24)
        var offset = ZipLong.getValue(header, 42)
        var needsZip64 = size == ZIP64_VALUE || compressed == ZIP64_VALUE || offset == ZIP64_VALUE
        var unicodeName: String? = null
        var pos = 0
        while (pos + 4 <= extra.size) {
            val id = ZipShort.getValue(extra, pos)
            val length = ZipShort.getValue(extra, pos + 2)
            pos += 4
            val end = pos + length
            if (end > extra.size) invalid()
            when (id) {
                // ZIP64 扩展只按顺序存放对应 32 位字段溢出的值。
                0x0001 -> {
                    fun read64(): Long {
                        if (pos + 8 > end) invalid()
                        val value = ZipEightByteInteger.getLongValue(extra, pos)
                        if (value < 0) invalid()
                        pos += 8
                        return value
                    }
                    if (size == ZIP64_VALUE) size = read64()
                    if (compressed == ZIP64_VALUE) compressed = read64()
                    if (offset == ZIP64_VALUE) offset = read64()
                    needsZip64 = false
                }
                // Info-ZIP Unicode Path，名称校验一致时才使用 UTF-8 扩展。
                0x7075 -> if (flags and 0x800 == 0 && length > 5 && extra[pos].toInt() == 1 &&
                    CRC32().apply { update(name) }.value == ZipLong.getValue(extra, pos + 1)
                ) {
                    unicodeName = String(extra, pos + 5, length - 5, Charsets.UTF_8)
                }
            }
            pos = end
        }
        val available = layout.centralOffset - layout.shift - 30L
        if (needsZip64 || offset > available || compressed > available - offset) invalid()
        val directory = endsInSeparator(name, unicodeName, flags) ||
            header[38].toInt() and 0x10 != 0 || header[41].toInt() and 0xf0 == 0x40
        if (directory && size != 0L) invalid()
        // 直写只接管首卷中的普通文件和目录，允许 DEFLATE 选项、数据描述符和 UTF-8 标志。
        val type = header[41].toInt() and 0xf0
        val ordinary = ZipShort.getValue(header, 34) == 0 && flags and 0x080e.inv() == 0 &&
            (type == 0 || type == 0x40 || type == 0x80)
        return Entry(name, unicodeName, flags, directory, ZipShort.getValue(header, 10), size,
            compressed, ZipLong.getValue(header, 16), layout.shift + offset, ordinary)
    }

    /** Shift_JIS 的「表」等双字节字符也以 0x5c 结束，不能直接当成目录分隔符。 */
    private fun endsInSeparator(raw: ByteArray, unicode: String?, flags: Int): Boolean {
        if (unicode != null) return unicode.endsWith('/') || unicode.endsWith('\\')
        if (raw.last().toInt() != '\\'.code) return raw.last().toInt() == '/'.code
        if (flags and 0x800 != 0 || raw.size == 1 || raw[raw.lastIndex - 1] >= 0) return true
        val charset = ZipNameEncoding.detectCharset(listOf(raw)) ?: return true
        return String(raw, charset).endsWith('\\')
    }

    private fun invalid(): Nothing = throw IOException("ZIP 中央目录损坏或不完整")
}
