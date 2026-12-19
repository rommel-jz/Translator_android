package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32

/**
 * 把 SAF 选中的单文件或分卷整理到本地临时目录，
 * 再通过文件头嗅探出真实格式（比扩展名更可靠）。
 *
 * 分卷处理策略：
 * - RAR 分卷：保留为独立分卷文件，交给 junrar 自行跨卷读取（简单拼接会丢失分卷边界）
 * - ZIP 分卷（.z01/.z02/.../​.zip）：按 zip4j 约定的文件名写入，交给 zip4j 分卷读取
 * - 其他格式（7z.001、tar.gz.001 等）：按顺序合并为单个临时文件
 */
object ArchivePreparer {

    private const val BUF = 256 * 1024

    data class Prepared(
        val file: File,
        val format: ArchiveFormat,
        /** 多卷时按顺序排列的全部分卷文件；非分卷为空 */
        val volumeFiles: List<File> = emptyList()
    )

    fun prepare(
        context: Context,
        uris: List<Uri>,
        fallbackFormat: ArchiveFormat,
        archiveName: String,
        workDir: File,
        onProgress: (Int) -> Unit
    ): Prepared {
        require(uris.isNotEmpty()) { "没有可读取的压缩包文件" }
        val sizes = uris.map { sizeOf(context, it) }
        val openers = uris.map { uri ->
            {
                context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("无法读取文件：$uri")
            }
        }
        return prepareStreams(openers, sizes, fallbackFormat, archiveName, workDir, onProgress)
    }

    /**
     * 纯 JVM 可测试的准备工作：把各卷内容写入 workDir，
     * 按格式决定保留分卷还是合并。
     */
    internal fun prepareStreams(
        openers: List<() -> InputStream>,
        sizes: List<Long>,
        fallbackFormat: ArchiveFormat,
        archiveName: String,
        workDir: File,
        onProgress: (Int) -> Unit
    ): Prepared {
        require(openers.isNotEmpty()) { "没有可读取的压缩包文件" }
        workDir.mkdirs()

        var totalBytes = sizes.sum().coerceAtLeast(1L)
        var copied = 0L
        var lastPercent = -1
        val partFiles = ArrayList<File>()
        try {
            val buf = ByteArray(BUF)
            openers.forEachIndexed { index, open ->
                val part = File(workDir, "vol_$index.tmp")
                open().use { ins ->
                    // 可定位的单文件直接跳到压缩包，避免先缓存整个视频再复制一份。
                    val match = if (openers.size == 1 && ins is FileInputStream && VolumeResolver.isMediaName(archiveName)) {
                        runCatching {
                            val channel = ins.channel
                            if (channel.position() != 0L || (sizes[0] > 0 && sizes[0] != channel.size())) null
                            else MediaArchiveDetector.detect(channel)?.also { channel.position(it.start) }
                        }.getOrNull()
                    } else null
                    if (match != null) totalBytes = match.endExclusive - match.start
                    part.outputStream().buffered(BUF).use { out ->
                        while (true) {
                            val want = if (match == null) buf.size else minOf(buf.size.toLong(), totalBytes - copied).toInt()
                            if (want == 0) break
                            val n = ins.read(buf, 0, want)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val p = (copied * 100 / totalBytes).toInt().coerceIn(0, 100)
                            if (p != lastPercent) {
                                lastPercent = p
                                onProgress(p)
                            }
                        }
                    }
                    if (match != null && copied != totalBytes) throw IllegalStateException("压缩包读取不完整")
                }
                partFiles.add(part)
            }
        } catch (e: Exception) {
            partFiles.forEach { it.delete() }
            throw e
        }

        if (partFiles.size == 1) {
            val single = partFiles[0]
            val sniffed = sniffFormat(single)
            if (sniffed != null) return Prepared(single, sniffed)
            // 文件头不是标准压缩包：尝试识别前置数据伪装包（SFX / 视频+压缩包等）
            normalizeEmbedded(single)?.let { normalized ->
                single.delete()
                return normalized
            }
            return Prepared(single, fallbackFormat)
        }

        val firstFormat = sniffFormat(partFiles[0]) ?: fallbackFormat

        // ZIP 分卷（.z01/.z02/.../.zip）：按 zip4j 约定命名，由 zip4j 分卷读取。
        // 仅当最后一卷的 EOCD 标明这是多卷 ZIP 时才走此分支，避免误判 .zip.001 这类字节切片。
        if (firstFormat == ArchiveFormat.ZIP &&
            archiveName.lowercase().endsWith(".zip") &&
            partFiles.size in 2..99 &&
            isSplitZipLastVolume(partFiles.last())
        ) {
            val base = File(archiveName.dropLast(4)).name
                .replace(Regex("""[\\/:*?"<>|]"""), "_")
                .ifBlank { "archive" }
            val renamed = ArrayList<File>()
            val n = partFiles.size
            for (i in 0 until n) {
                val target = if (i == n - 1) {
                    File(workDir, "$base.zip")
                } else {
                    File(workDir, "$base.z" + (i + 1).toString().padStart(2, '0'))
                }
                if (target.exists()) target.delete()
                if (!partFiles[i].renameTo(target)) {
                    throw IllegalStateException("无法整理分卷文件：${partFiles[i].name}")
                }
                renamed.add(target)
            }
            onProgress(100)
            return Prepared(file = renamed.last(), format = ArchiveFormat.ZIP, volumeFiles = renamed)
        }

        // RAR 分卷：保留独立文件，交给 junrar 的分卷读取
        if (firstFormat == ArchiveFormat.RAR) {
            val renamed = ArrayList<File>()
            partFiles.forEachIndexed { i, part ->
                val target = File(workDir, "vol_${i + 1}.rar")
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    throw IllegalStateException("无法整理分卷文件：${part.name}")
                }
                renamed.add(target)
            }
            onProgress(100)
            return Prepared(file = renamed.first(), format = ArchiveFormat.RAR, volumeFiles = renamed)
        }

        // 其他分卷（7z.001 等）按顺序拼接为单个文件
        val tempFile = File(workDir, "archive.tmp")
        if (tempFile.exists()) tempFile.delete()
        try {
            tempFile.outputStream().buffered(BUF).use { out ->
                partFiles.forEach { part ->
                    part.inputStream().use { it.copyTo(out) }
                }
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        } finally {
            partFiles.forEach { it.delete() }
        }
        val sniffedMerged = sniffFormat(tempFile)
        if (sniffedMerged != null) return Prepared(tempFile, sniffedMerged)
        normalizeEmbedded(tempFile)?.let { normalized ->
            tempFile.delete()
            return normalized
        }
        return Prepared(tempFile, fallbackFormat)
    }

    /** 文件中检测到的内嵌压缩包（前置数据 / 自解压伪装包） */
    internal data class EmbeddedArchive(val format: ArchiveFormat, val offset: Long)

    /**
     * 处理文件头不是标准压缩包的情况：
     * 1. 前面拼接了数据的 ZIP（含 SFX / 视频+ZIP）：按 EOCD 偏移切出 ZIP
     * 2. 前面拼接了数据的 7z / RAR（如自解压程序）：扫描魔数后切出
     * 返回切出的临时文件与真实格式；无法识别时返回 null。
     */
    internal fun normalizeEmbedded(file: File): Prepared? {
        ArchiveExtractor.normalizeZipWithPrefix(file)?.let { slice ->
            return Prepared(file = slice, format = ArchiveFormat.ZIP)
        }
        val embedded = findEmbeddedArchive(file) ?: return null
        val slice = sliceFrom(file, embedded.offset) ?: return null
        return Prepared(file = slice, format = embedded.format)
    }

    private const val EMBEDDED_SCAN_CHUNK = 64 * 1024

    /**
     * 顺序扫描文件，寻找内嵌的 7z / RAR / XZ / TAR 签名（offset > 0）。
     * 7z 起始头、XZ 流头、TAR 头都用校验和验证，避免在普通数据（图片/视频）里误报。
     */
    internal fun findEmbeddedArchive(file: File): EmbeddedArchive? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val chunk = ByteArray(EMBEDDED_SCAN_CHUNK + 8)
                findEmbeddedArchive(raf.length()) { offset, size ->
                    raf.seek(offset)
                    val buffer = if (size == chunk.size) chunk else ByteArray(size)
                    raf.readFully(buffer)
                    buffer
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 文件夹探测和完整解压使用同一套签名及校验规则，探测时可限定读取范围。 */
    internal fun findEmbeddedArchive(
        length: Long,
        startAt: Long = 0,
        readAt: (Long, Int) -> ByteArray
    ): EmbeddedArchive? {
        var start = startAt
        while (start < length) {
            val want = minOf(EMBEDDED_SCAN_CHUNK + 8L, length - start).toInt()
            val buf = readAt(start, want)
            val off = buf.size
            if (off < 8) break
            // i 最多到 off-8，保证 RAR5 的 8 字节签名完整落在缓冲区内
            for (i in 0 until off - 7) {
                val abs = start + i
                if (abs == 0L) continue
                val b0 = buf[i].toInt() and 0xFF
                if (b0 == 0x37) {
                    // 7z: 37 7A BC AF 27 1C
                    if (buf[i + 1] == 0x7A.toByte() && buf[i + 2] == 0xBC.toByte() &&
                        buf[i + 3] == 0xAF.toByte() && buf[i + 4] == 0x27.toByte() &&
                        buf[i + 5] == 0x1C.toByte() && validSevenZStart(readAt, abs)
                    ) {
                        return EmbeddedArchive(ArchiveFormat.SEVEN_Z, abs)
                    }
                } else if (b0 == 0x52) {
                    // RAR4: Rar!\x1a\x07\x00；RAR5: Rar!\x1a\x07\x01\x00
                    if (buf[i + 1] == 0x61.toByte() && buf[i + 2] == 0x72.toByte() &&
                        buf[i + 3] == 0x21.toByte() && buf[i + 4] == 0x1A.toByte() &&
                        buf[i + 5] == 0x07.toByte()
                    ) {
                        if (buf[i + 6] == 0x00.toByte() && abs + 20 <= length) {
                            return EmbeddedArchive(ArchiveFormat.RAR, abs)
                        }
                        if (buf[i + 6] == 0x01.toByte() && buf[i + 7] == 0x00.toByte() && abs + 15 <= length) {
                            return EmbeddedArchive(ArchiveFormat.RAR, abs)
                        }
                    }
                } else if (b0 == 0xFD) {
                    // XZ: FD 37 7A 58 5A 00
                    if (buf[i + 1] == 0x37.toByte() && buf[i + 2] == 0x7A.toByte() &&
                        buf[i + 3] == 0x58.toByte() && buf[i + 4] == 0x5A.toByte() &&
                        buf[i + 5] == 0x00.toByte() && validXzStart(readAt, abs)
                    ) {
                        return EmbeddedArchive(ArchiveFormat.XZ, abs)
                    }
                } else if (b0 == 0x75) {
                    // TAR 头 ustar 魔数（在头内偏移 257），起点 = 当前位置 - 257
                    if (buf[i + 1] == 0x73.toByte() && buf[i + 2] == 0x74.toByte() &&
                        buf[i + 3] == 0x61.toByte() && buf[i + 4] == 0x72.toByte()
                    ) {
                        val tarStart = abs - 257
                        if (tarStart > 0 && validTarHeaderAt(readAt, tarStart)) {
                            return EmbeddedArchive(ArchiveFormat.TAR, tarStart)
                        }
                    }
                }
            }
            if (off <= EMBEDDED_SCAN_CHUNK) break
            start += EMBEDDED_SCAN_CHUNK
        }
        return null
    }

    /** 校验 7z 起始头（版本号与 StartHeader CRC），避免在普通数据里误报 */
    private fun validSevenZStart(readAt: (Long, Int) -> ByteArray, offset: Long): Boolean {
        return try {
            val head = readAt(offset, 32)
            if (head.size < 32) return false
            if ((head[6].toInt() and 0xFF) != 0) return false
            val stored = (head[8].toLong() and 0xFF) or
                ((head[9].toLong() and 0xFF) shl 8) or
                ((head[10].toLong() and 0xFF) shl 16) or
                ((head[11].toLong() and 0xFF) shl 24)
            val crc = CRC32()
            crc.update(head, 12, 20)
            crc.value == stored
        } catch (_: Exception) {
            false
        }
    }

    /** 校验 XZ 流头（stream flags 与 CRC32），避免在普通数据里误报 */
    private fun validXzStart(readAt: (Long, Int) -> ByteArray, offset: Long): Boolean {
        return try {
            val head = readAt(offset, 12)
            if (head.size < 12) return false
            if ((head[6].toInt() and 0xFF) != 0) return false
            val stored = (head[8].toLong() and 0xFF) or
                ((head[9].toLong() and 0xFF) shl 8) or
                ((head[10].toLong() and 0xFF) shl 16) or
                ((head[11].toLong() and 0xFF) shl 24)
            val crc = CRC32()
            crc.update(head, 6, 2)
            crc.value == stored
        } catch (_: Exception) {
            false
        }
    }

    /** 校验 TAR 头（ustar 魔数 + 512 字节头校验和） */
    private fun validTarHeaderAt(readAt: (Long, Int) -> ByteArray, tarStart: Long): Boolean {
        if (tarStart < 0) return false
        return try {
            val hdr = readAt(tarStart, 512)
            if (hdr.size < 512) return false
            if (hdr[257] != 0x75.toByte() || hdr[258] != 0x73.toByte() ||
                hdr[259] != 0x74.toByte() || hdr[260] != 0x61.toByte() ||
                hdr[261] != 0x72.toByte()
            ) return false
            var stored = 0L
            var anyDigit = false
            for (i in 148 until 156) {
                val c = hdr[i].toInt() and 0xFF
                if (c == 0) break
                if (c == ' '.code) continue
                if (c < '0'.code || c > '7'.code) return false
                stored = stored * 8 + (c - '0'.code)
                anyDigit = true
            }
            if (!anyDigit) return false
            var unsignedSum = 0L
            var signedSum = 0L
            for (i in hdr.indices) {
                val b = hdr[i]
                val isChk = i in 148 until 156
                unsignedSum += if (isChk) ' '.code.toLong() else (b.toInt() and 0xFF).toLong()
                signedSum += if (isChk) ' '.code.toLong() else b.toInt().toLong()
            }
            stored == unsignedSum || stored == signedSum
        } catch (_: Exception) {
            false
        }
    }

    /** 从 offset 起把剩余数据切到同目录临时文件 */
    internal fun sliceFrom(source: File, offset: Long): File? {
        if (offset <= 0 || offset >= source.length()) return null
        val parent = source.parentFile ?: return null
        val out = File(parent, "embedded_${System.nanoTime()}.tmp")
        return try {
            RandomAccessFile(source, "r").use { raf ->
                raf.seek(offset)
                out.outputStream().buffered(BUF).use { os ->
                    val buf = ByteArray(BUF)
                    while (true) {
                        val n = raf.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                    }
                }
            }
            out
        } catch (_: Exception) {
            out.delete()
            null
        }
    }

    private fun sizeOf(context: Context, uri: Uri): Long = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            if (afd.length > 0) afd.length else 0L
        } ?: 0L
    } catch (_: Exception) {
        0L
    }

    /** 读取 ZIP 末尾 EOCD，判断是否为多卷 ZIP（numberOfThisDisk > 0） */
    private fun isSplitZipLastVolume(file: File): Boolean {
        val length = file.length()
        if (length < 22) return false
        val tailLen = minOf(length, 65557L).toInt()
        val tail = ByteArray(tailLen)
        try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(length - tailLen)
                raf.readFully(tail)
            }
        } catch (_: Exception) {
            return false
        }
        for (i in tailLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                val disk = (tail[i + 4].toInt() and 0xFF) or ((tail[i + 5].toInt() and 0xFF) shl 8)
                return disk > 0
            }
        }
        return false
    }

    /** 根据文件头识别压缩格式；无法识别返回 null */
    fun sniffFormat(file: File): ArchiveFormat? {
        val head = ByteArray(512)
        val n = file.inputStream().use { it.read(head) }
        return sniffFormat(head, n)
    }

    internal fun sniffFormat(head: ByteArray, n: Int = head.size): ArchiveFormat? {
        if (n < 4) return null
        fun b(i: Int) = head[i].toInt() and 0xFF

        // ZIP: PK\x03\x04 或空包 PK\x05\x06
        if (b(0) == 0x50 && b(1) == 0x4B && (b(2) == 3 || b(2) == 5) && (b(3) == 4 || b(3) == 6)) {
            return ArchiveFormat.ZIP
        }
        // RAR: "Rar!\x1a\x07"
        if (n >= 7 && b(0) == 0x52 && b(1) == 0x61 && b(2) == 0x72 && b(3) == 0x21 && b(4) == 0x1A && b(5) == 0x07) {
            return ArchiveFormat.RAR
        }
        // 7z: 37 7A BC AF 27 1C
        if (n >= 6 && b(0) == 0x37 && b(1) == 0x7A && b(2) == 0xBC && b(3) == 0xAF && b(4) == 0x27 && b(5) == 0x1C) {
            return ArchiveFormat.SEVEN_Z
        }
        // gzip: 1F 8B
        if (b(0) == 0x1F && b(1) == 0x8B) return ArchiveFormat.GZIP
        // bzip2: "BZh"
        if (n >= 3 && b(0) == 0x42 && b(1) == 0x5A && b(2) == 0x68) return ArchiveFormat.BZIP2
        // xz: FD 37 7A 58 5A 00
        if (n >= 6 && b(0) == 0xFD && b(1) == 0x37 && b(2) == 0x7A && b(3) == 0x58 && b(4) == 0x5A && b(5) == 0x00) {
            return ArchiveFormat.XZ
        }
        // tar: 偏移 257 处为 "ustar"
        if (n >= 263 && b(257) == 0x75 && b(258) == 0x73 && b(259) == 0x74 && b(260) == 0x61 && b(261) == 0x72) {
            return ArchiveFormat.TAR
        }
        return null
    }
}
