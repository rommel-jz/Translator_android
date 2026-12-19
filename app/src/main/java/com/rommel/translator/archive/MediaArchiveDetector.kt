package com.rommel.translator.archive

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** 文件页和首页共用的媒体探测。只读取局部数据，不在浏览时创建缓存文件。 */
internal object MediaArchiveDetector {
    data class Match(val format: ArchiveFormat, val start: Long, val endExclusive: Long)

    fun detect(channel: FileChannel): Match? {
        var window = ByteArray(0)
        return detect(channel.size()) { offset, size ->
            // 只有大块的顺序扫描复用窗口，签名校验的小读取不会覆盖当前扫描块。
            val bytes = if (size >= 64 * 1024) {
                if (window.size != size) window = ByteArray(size)
                window
            } else ByteArray(size)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, offset + buffer.position()) <= 0) break
            }
            if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
        }
    }

    fun detect(length: Long, readAt: (Long, Int) -> ByteArray): Match? {
        if (length < 8) return null
        val head = readAt(0, minOf(length, 512L).toInt())
        if (head.size < 8) return null
        val direct = ArchivePreparer.sniffFormat(head)
        if (direct != null && direct != ArchiveFormat.ZIP) return Match(direct, 0, length)

        val jpeg = head[0] == 0xff.toByte() && head[1] == 0xd8.toByte()
        val png = head[0] == 0x89.toByte() && head.decodeToString(1, 4) == "PNG"
        // 正常 JPEG / PNG 到结束标记就结束，避免逐张扫描相册中的照片。
        if (jpeg && readAt(length - 2, 2).contentEquals(byteArrayOf(-1, -39))) return null
        if (png && readAt(length - 8, 8).contentEquals(PNG_END)) return null
        val start = if (head.decodeToString(4, 8) == "ftyp") skipVideoBoxes(length, readAt) else 0L
        if (start == length) return null

        // ZIP 直接从尾部的目录记录定位，前面的图片或视频可以任意大。
        ArchiveExtractor.findZipLayout(length, readAt)?.let {
            return Match(ArchiveFormat.ZIP, it.shift, it.zipEnd)
        }
        // 其他格式复用解压器的签名校验。非常规长前缀还可以在菜单里手动尝试完整解压。
        val limit = if (jpeg || png) 8L * 1024 * 1024 else 512L * 1024
        val end = start + minOf(length - start, limit)
        val embedded = ArchivePreparer.findEmbeddedArchive(end, start, readAt) ?: return null
        return Match(embedded.format, embedded.offset, length)
    }

    private val PNG_END = byteArrayOf(73, 69, 78, 68, -82, 66, 96, -126)
    private val BOX_TYPES = setOf("ftyp", "moov", "mdat", "free", "wide", "skip", "moof", "mfra", "sidx", "uuid", "meta")

    /** MP4 / MOV 的顶层 box 带长度，可以直接跳过数 GB 的视频数据。 */
    private fun skipVideoBoxes(length: Long, readAt: (Long, Int) -> ByteArray): Long {
        var pos = 0L
        repeat(256) {
            if (length - pos < 8) return pos
            val header = readAt(pos, minOf(16L, length - pos).toInt())
            if (header.size < 8 || header.decodeToString(4, 8) !in BOX_TYPES) return pos
            val buffer = ByteBuffer.wrap(header)
            val size = buffer.int.toLong() and 0xffffffffL
            val extended = size == 1L && header.size >= 16
            val step = if (extended) buffer.getLong(8) else size
            if (step < (if (extended) 16 else 8) || step > length - pos) return pos
            pos += step
        }
        return pos
    }
}
