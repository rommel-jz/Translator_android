package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ZipCentralDirectory
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.utils.BoundedSeekableByteChannelInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** SAF 允许读描述符却不允许系统解析器重新打开路径时，只取二进制清单。
 * 临时文件仅供系统读取包名和版本，不用于安装、签名校验或清理。 */
internal fun <T> withApkMetadata(cache: File, channel: FileChannel, read: (File) -> T): T? {
    val layout = ArchiveExtractor.findZipLayout(channel.size()) { offset, size ->
        val data = ByteBuffer.allocate(size)
        while (data.hasRemaining()) check(channel.read(data, offset + data.position()) > 0)
        data.array()
    } ?: return null
    val name = "AndroidManifest.xml"
    val bytes = name.toByteArray()
    var manifest: ZipCentralDirectory.Entry? = null
    ZipCentralDirectory.visit(channel, layout) { item ->
        if (item.rawName.contentEquals(bytes)) {
            if (manifest != null) error("多个安装包清单")
            manifest = item
        }
        true
    }
    val entry = manifest ?: return null
    if (entry.encrypted || entry.size !in 1L..(2L * 1024 * 1024) ||
        entry.compressedSize > 3L * 1024 * 1024 || entry.method !in setOf(0, 8)) return null
    val stream = BoundedSeekableByteChannelInputStream(entry.offset, layout.centralOffset - entry.offset, channel)
    val data = ByteArray(entry.size.toInt())
    ZipArchiveInputStream(stream.buffered()).use { zip ->
        val header = zip.nextEntry ?: return null
        if (header.method != entry.method || !header.rawName.contentEquals(bytes)) return null
        DataInputStream(zip).readFully(data)
        if (zip.read() != -1 || CRC32().apply { update(data) }.value != entry.crc) return null
    }
    val stub = File.createTempFile("manifest-", ".apk", cache)
    return try {
        ZipOutputStream(stub.outputStream().buffered()).use {
            it.putNextEntry(ZipEntry(name))
            it.write(data)
            it.closeEntry()
        }
        read(stub)
    } finally {
        stub.delete()
    }
}
