package com.rommel.translator.archive

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Base64
import java.util.TreeMap

/** 随机读取普通单卷 ZIP。只保留有界的目录索引和一个解码缓冲区，无需复制整个包。 */
internal class DirectZip private constructor(
    private val channel: FileChannel,
    private val layout: ArchiveExtractor.ZipLayout,
    private val charset: Charset?,
    private val headers: List<ZipCentralDirectory.Entry>,
    val entries: List<Item>,
    val totalSize: Long,
    val fingerprint: String
) {
    data class Item(
        val path: String, val size: Long, val crc: Long, val directory: Boolean,
        internal val index: Int = -1
    )

    private val buffer = ByteArray(64 * 1024)

    /** 可在关闭原句柄后复核当前文档，无需保留原通道和整个条目列表。 */
    class Identity(private val layout: ArchiveExtractor.ZipLayout, private val expected: String) {
        fun matches(current: FileChannel, check: () -> Unit) =
            current.size() == layout.zipEnd && fingerprint(current, layout, check) == expected
    }

    val identity = Identity(layout, fingerprint)

    fun unchanged(current: FileChannel, check: () -> Unit) = identity.matches(current, check)

    /** 只访问指定条目的本地头及数据，恢复时无需顺序解码之前的条目。 */
    fun write(item: Item, output: OutputStream, onBytes: (Long) -> Unit) {
        require(!item.directory && entries.getOrNull(item.index) == item)
        if (channel.size() != layout.zipEnd) throw IOException("ZIP 文件大小已变化，请重新选择")
        val entry = headers[item.index]
        val end = headers.getOrNull(item.index + 1)?.offset ?: layout.centralOffset
        ArchiveExtractor.readZipEntry(channel, entry, end, charset) { zip ->
            ArchiveExtractor.copyZipEntry(item.path, zip, output, item.size, item.crc, buffer, onBytes)
            true
        }
    }

    companion object {
        private const val MAX_ENTRIES = 20_000
        private const val MAX_CENTRAL_BYTES = 4 * 1024 * 1024

        fun layout(channel: FileChannel, length: Long) =
            ArchiveExtractor.findZipLayout(length, 65_557) { offset, size ->
                val target = ByteBuffer.allocate(size)
                while (target.hasRemaining()) {
                    if (channel.read(target, offset + target.position()) <= 0) throw IOException("无法定位 ZIP 目录")
                }
                target.array()
            }

        /** 不适合直写时返回 null，由调用方在创建任何输出前选择旧流程。 */
        fun open(channel: FileChannel, check: () -> Unit): DirectZip? {
            check()
            val length = try { channel.size() } catch (_: IOException) { return null }
            val layout = layout(channel, length) ?: return null
            if (layout.shift != 0L || layout.zipEnd != length || layout.entryCount !in 1L..MAX_ENTRIES.toLong() ||
                layout.centralSize > MAX_CENTRAL_BYTES) return null

            val charset = ZipNameEncoding.detect(channel, layout)
            val paths = Paths()
            val headers = ArrayList<ZipCentralDirectory.Entry>(layout.entryCount.toInt())
            val items = ArrayList<Item>(layout.entryCount.toInt())
            var total = 0L
            var nextOffset = 0L
            ZipCentralDirectory.visit(channel, layout) { entry ->
                check()
                // 带数据描述符的 STORE 仍交给原有的 Commons ZipFile 路径。
                val supported = when (entry.method) {
                    0 -> !entry.hasDataDescriptor && entry.compressedSize == entry.size
                    8 -> true
                    else -> false
                }
                if (!entry.ordinary || !supported ||
                    entry.offset < nextOffset || entry.size > Long.MAX_VALUE - total) return@visit false
                val dataEnd = entry.offset + 30L + entry.compressedSize
                if (layout.centralOffset - dataEnd < entry.rawName.size) return@visit false
                nextOffset = dataEnd + entry.rawName.size
                val path = paths.add(entry.name(charset), entry.isDirectory) ?: return@visit false
                total += entry.size
                items.add(Item(path, entry.size, entry.crc, entry.isDirectory, headers.size))
                headers.add(entry)
                true
            }
            if (items.size.toLong() != layout.entryCount) return null
            // 文件写入时再校验，目录只创建一次，必须在发布之前核实其本地内容。
            headers.forEachIndexed { index, entry ->
                if (entry.isDirectory) {
                    check()
                    val end = headers.getOrNull(index + 1)?.offset ?: layout.centralOffset
                    try {
                        ArchiveExtractor.verifyZipDirectory(channel, entry, end, charset)
                    } catch (e: IOException) {
                        throw IOException("ZIP 目录校验失败「${items[index].path}」：${e.message}", e)
                    }
                }
            }
            val fingerprint = fingerprint(channel, layout, check)
            return DirectZip(channel, layout, charset, headers, items, total, fingerprint)
        }

        /** 包含每个条目的原始名称、位置、大小、CRC 和尾部目录记录。 */
        private fun fingerprint(channel: FileChannel, layout: ArchiveExtractor.ZipLayout, check: () -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val block = ByteBuffer.allocate(64 * 1024)
            var offset = layout.centralOffset
            while (offset < layout.zipEnd) {
                check()
                block.clear()
                block.limit(minOf(layout.zipEnd - offset, block.capacity().toLong()).toInt())
                val count = channel.read(block, offset)
                if (count <= 0) throw IOException("ZIP 中央目录读取不完整")
                digest.update(block.array(), 0, count)
                offset += count
            }
            return "${layout.zipEnd}:" + Base64.getEncoder().encodeToString(digest.digest())
        }
    }

    /** 也记下隐含的父目录，以免大小写别名或文件和目录冲突导致 SAF 自动重命名。 */
    private class Paths {
        private class Node(val path: String, val directory: Boolean, var explicit: Boolean)
        private val seen = TreeMap<String, Node>(String.CASE_INSENSITIVE_ORDER)
        private var characters = 0

        fun add(name: String, directory: Boolean): String? {
            val normalized = name.replace('\\', '/')
            val path = if (directory) normalized.removeSuffix("/") else normalized
            if (path.length !in 1..1024) return null
            val parts = path.split('/')
            if (parts.size > 64) return null
            var prefix = ""
            for ((index, part) in parts.withIndex()) {
                if (part.isBlank() || part.endsWith('.') || part.endsWith(' ') ||
                    part.any { it < ' ' || it in ":*?\"<>|\u007f\ufffd" } ||
                    part.toByteArray().size > 255) return null
                prefix = if (index == 0) part else "$prefix/$part"
                val last = index == parts.lastIndex
                val old = seen[prefix]
                if (old == null) {
                    characters += prefix.length
                    if (seen.size >= MAX_ENTRIES || characters > 2_000_000) return null
                    seen[prefix] = Node(prefix, !last || directory, last)
                } else {
                    if (old.path != prefix || !old.directory || last && (!directory || old.explicit)) return null
                    if (last) old.explicit = true
                }
            }
            return path
        }
    }
}
