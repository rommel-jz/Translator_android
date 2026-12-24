package com.rommel.translator.archive

import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.UnrarCallback
import com.github.junrar.Junrar
import com.github.junrar.volume.FileVolume
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.enums.AesVersion
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.BoundedSeekableByteChannelInputStream
import org.tukaani.xz.LZMAInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.util.zip.CRC32

/**
 * 解压分发器：按嗅探出的格式调用对应引擎，把内容解到本地目录。
 * 所有输出路径都经过 canonicalPath 校验，防止目录穿越（Zip Slip）。
 */
object ArchiveExtractor {

    /** 完整解压返回 true。跳过越界路径、链接或重复项时保留可用输出，但不允许自动清理。 */
    fun extract(
        archive: File,
        format: ArchiveFormat,
        displayName: String,
        password: String?,
        destDir: File,
        volumeFiles: List<File> = emptyList(),
        onBytes: ((Long, Long) -> Unit)? = null,
        selected: List<PreviewEntry>? = null,
        onProgress: (percent: Int, currentFile: String) -> Unit
    ): Boolean {
        val selection = selected?.let(::EntrySelection)
        destDir.mkdirs()

        var effectiveFile = archive
        var effectiveFormat = format
        var embeddedTemp: File? = null
        var effectiveVolumeFiles = volumeFiles

        // 分卷 ZIP 的末卷可能以任意数据开头，不能当作单文件重新嗅探。
        if (format == ArchiveFormat.ZIP && volumeFiles.size > 1) {
            return extractZip4j(archive, password, destDir, onBytes, onProgress, null, selection = selection)
        }
        val sniffed = ArchivePreparer.sniffFormat(archive)
        if (sniffed != null) {
            // 以文件头为准，不信扩展名（扩展名可能被改错）
            effectiveFormat = sniffed
        } else {
            // 文件头不是标准压缩包：先尝试「前置数据 + ZIP」（含 Zip64 / 尾部附加数据）
            val normalized = normalizeZipWithPrefix(archive)
            if (normalized != null) {
                try {
                    return extractZip(normalized, password, destDir, onBytes, onProgress, selection)
                } finally {
                    normalized.delete()
                }
            }
            // 再扫描内嵌的 7z / RAR / XZ / TAR 签名（图片/视频/SFX + 压缩包）
            val embedded = ArchivePreparer.findEmbeddedArchive(archive)
            if (embedded != null) {
                val slice = ArchivePreparer.sliceFrom(archive, embedded.offset)
                if (slice != null) {
                    effectiveFile = slice
                    effectiveFormat = embedded.format
                    embeddedTemp = slice
                    if (volumeFiles.size > 1 && embedded.format == ArchiveFormat.RAR) {
                        // 分卷 RAR 首卷带前置数据时，用切出的首卷替换
                        effectiveVolumeFiles = listOf(slice) + volumeFiles.drop(1)
                    }
                }
            }
        }
        return try {
            check(selection == null || effectiveFormat == ArchiveFormat.ZIP ||
                effectiveFormat == ArchiveFormat.SEVEN_Z || effectiveFormat == ArchiveFormat.TAR ||
                effectiveFormat == ArchiveFormat.RAR
            ) { "格式已变化或不支持选择性解压，请重新预览" }
            // RAR 解码器有时对缺密码只返回空结果。先读加密标记，ZIP 和 7z 则直接使用解码器的信号。
            if (effectiveFormat == ArchiveFormat.RAR && password.isNullOrEmpty() &&
                ArchiveProbe(effectiveFile, effectiveFormat, effectiveVolumeFiles).use { it.isEncrypted() }
            ) throw ArchivePasswordRequired()
            when (effectiveFormat) {
                ArchiveFormat.ZIP -> extractZip(effectiveFile, password, destDir, onBytes, onProgress, selection)
                ArchiveFormat.SEVEN_Z -> extract7z(effectiveFile, password, destDir, onBytes, onProgress, selection)
                ArchiveFormat.RAR -> if (selection == null) {
                    extractRar(effectiveFile, password, destDir, effectiveVolumeFiles, onBytes, onProgress)
                } else {
                    check(effectiveVolumeFiles.size <= 1) { "分卷 RAR 仅支持整包解压" }
                    extractSelectedRar(effectiveFile, password, destDir, selection, onBytes, onProgress)
                }
                ArchiveFormat.TAR -> extractTar(effectiveFile, destDir, onBytes, onProgress, selection)
                ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                    extractStreamArchive(effectiveFile, displayName, destDir, onBytes, onProgress)
                ArchiveFormat.UNKNOWN -> throw IllegalStateException("无法识别的压缩格式")
            }
        } catch (e: Exception) {
            // 7z 目录或数据解码时输错密码也会报校验失败。只在确认加密后才允许重新输入。
            val decodeError = when (effectiveFormat) {
                ArchiveFormat.SEVEN_Z -> e is org.tukaani.xz.CorruptedInputException ||
                    e is IOException && e.message.orEmpty().contains("checksum", ignoreCase = true)
                ArchiveFormat.RAR -> e is com.github.junrar.exception.RarException
                else -> false
            }
            if (decodeError && !password.isNullOrEmpty() && !e.isDecoderMemoryLimit() &&
                ArchiveProbe(effectiveFile, effectiveFormat, effectiveVolumeFiles).use { it.isEncrypted() }
            ) throw ArchivePasswordRequired(e)
            throw e
        } finally {
            embeddedTemp?.delete()
        }
    }

    private fun extractZip(
        archive: File,
        password: String?,
        destDir: File,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        selection: EntrySelection? = null
    ): Boolean {
        // 仅靠本地文件头无法区分完整 ZIP 和恰好在条目边界截断的下载。
        val layout = findZipLayout(archive) ?: throw IOException("ZIP 中央目录损坏或不完整，请检查下载和分卷")
        var encrypted = false
        var needsRandomAccess = false
        var totalBytes = 0L
        ZipCentralDirectory.visit(archive, layout) { entry ->
            if (entry.encrypted) encrypted = true
            if ((entry.method != 0 && entry.method != 8) || (entry.method == 0 && entry.hasDataDescriptor)) {
                needsRandomAccess = true
            }
            if (!entry.isDirectory) totalBytes = Math.addExact(totalBytes, entry.size)
            true
        }
        val charset = ZipNameEncoding.detect(archive, layout)
        // 先按目录选择引擎。任一校验失败都不得再换成忽略校验的引擎。
        if (encrypted) return extractZip4j(archive, password, destDir, onBytes, onProgress, charset, layout.entryCount, selection)
        val writer = ZipWriter(destDir, selection?.bytes ?: totalBytes, onBytes, onProgress, selection)
        if (needsRandomAccess) {
            extractZipByCommonsZipFile(archive, writer, charset, layout.entryCount)
        } else {
            // 常见 STORE、DEFLATE 每次仅解析一个本地头，按中央目录精确定位并校验。
            archive.inputStream().use { source ->
                ZipCentralDirectory.visit(archive, layout) { entry ->
                    val name = entry.name(charset)
                    if (entry.isDirectory) {
                        if (selection == null) verifyZipDirectory(source.channel, entry, layout.centralOffset, charset)
                        writer.directory(name)
                    } else if (writer.include(name, entry.size, entry.crc)) {
                        readZipEntry(source.channel, entry, layout.centralOffset, charset) { zip ->
                            writer.write(name, zip, entry.size, entry.crc)
                        }
                    }
                    true
                }
            }
        }
        return writer.finish()
    }

    /** 目录同样有本地头，DEFLATE 压缩的空目录还有合法的压缩流，不能只相信目录表上的 0。 */
    internal fun verifyZipDirectory(
        source: FileChannel, entry: ZipCentralDirectory.Entry, end: Long, charset: Charset?
    ) {
        readZipEntry(source, entry, end, charset) { zip ->
            if (entry.crc != 0L || zip.read() != -1) {
                throw IOException("ZIP 目录条目包含异常数据：${entry.name(charset)}")
            }
            true
        }
    }

    /** 暂存和直写共用本地头及压缩长度校验。consume 返回 false 表示因目标冲突跳过了此条目。 */
    internal fun readZipEntry(
        source: FileChannel, entry: ZipCentralDirectory.Entry, end: Long,
        charset: Charset?, consume: (ZipArchiveInputStream) -> Boolean
    ) {
        val part = BoundedSeekableByteChannelInputStream(entry.offset, end - entry.offset, source)
        // 解码器内部会做小块读取，大文件加缓冲，避免每次都重新定位文件。
        val input = if (entry.compressedSize >= 64 * 1024) part.buffered(64 * 1024) else part
        ZipArchiveInputStream(input, charset?.name() ?: "UTF-8").use { zip ->
            val local = zip.nextEntry ?: throw IOException("ZIP 条目缺失：${entry.name(charset)}")
            if (local.method != entry.method || !entry.rawName.contentEquals(local.rawName) ||
                local.generalPurposeBit.usesEncryption() != entry.encrypted ||
                local.generalPurposeBit.usesDataDescriptor() != entry.hasDataDescriptor ||
                (!entry.hasDataDescriptor && (local.crc != entry.crc || local.size != entry.size ||
                    local.compressedSize != entry.compressedSize))) {
                throw IOException("ZIP 文件头与中央目录不符：${entry.name(charset)}")
            }
            if (consume(zip) && zip.compressedCount != entry.compressedSize) {
                throw IOException("ZIP 条目压缩长度异常：${entry.name(charset)}")
            }
        }
    }

    internal const val ZIP_TAIL_SCAN_STANDARD = 65557
    internal const val ZIP_TAIL_SCAN_EXTENDED = 1024 * 1024

    private data class EocdFields(
        val eocdAbs: Long,
        val diskNumber: Int,
        val cdStartDisk: Int,
        val diskEntries: Int,
        val totalEntries: Int,
        val commentLen: Int,
        val cdSize: Long,
        val cdOffset: Long
    )

    internal data class ZipLayout(
        val shift: Long,
        val zipEnd: Long,
        val centralOffset: Long,
        val centralSize: Long,
        val entryCount: Long
    )

    private fun readU16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFF) or
            ((buf[off + 1].toLong() and 0xFF) shl 8) or
            ((buf[off + 2].toLong() and 0xFF) shl 16) or
            ((buf[off + 3].toLong() and 0xFF) shl 24)

    private fun readU64(buf: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((buf[off + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    private fun hasSig(buf: ByteArray, off: Int, b0: Int, b1: Int, b2: Int, b3: Int): Boolean =
        buf[off] == b0.toByte() && buf[off + 1] == b1.toByte() &&
            buf[off + 2] == b2.toByte() && buf[off + 3] == b3.toByte()

    private fun findEocd(
        length: Long,
        tailLen: Int,
        readAt: (Long, Int) -> ByteArray
    ): EocdFields? {
        if (tailLen < 22) return null
        val tail = readAt(length - tailLen, tailLen)
        if (tail.size < tailLen) return null
        for (i in tailLen - 22 downTo 0) {
            if (hasSig(tail, i, 0x50, 0x4B, 0x05, 0x06)) {
                return EocdFields(
                    eocdAbs = length - tailLen + i,
                    diskNumber = readU16(tail, i + 4),
                    cdStartDisk = readU16(tail, i + 6),
                    diskEntries = readU16(tail, i + 8),
                    totalEntries = readU16(tail, i + 10),
                    commentLen = readU16(tail, i + 20),
                    cdSize = readU32(tail, i + 12),
                    cdOffset = readU32(tail, i + 16)
                )
            }
        }
        return null
    }

    /** 数字分卷的结束记录可以跨卷，也可能跟有附加数据。这里只判断是否还要等下一卷。 */
    internal fun hasZipEnd(tail: ByteArray): Boolean {
        val end = findEocd(tail.size.toLong(), tail.size) { _, _ -> tail } ?: return false
        return end.eocdAbs + 22 + end.commentLen <= tail.size
    }

    internal fun findZipLayout(archive: File): ZipLayout? {
        val length = archive.length()
        if (length < 22) return null
        return try {
            RandomAccessFile(archive, "r").use { raf ->
                val window = ByteArray(minOf(length, ZIP_TAIL_SCAN_STANDARD.toLong()).toInt())
                findZipLayout(length) { offset, size ->
                    val buf = if (size == window.size) window else ByteArray(size)
                    raf.seek(offset)
                    raf.readFully(buf)
                    buf
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 通过随机读取回调分析 ZIP 结构（也能用于 SAF 文件描述符，不必复制整个文件）。
     * 返回前置数据长度 shift 与 ZIP 段结束位置。普通 ZIP 的 shift 为 0。
     */
    internal fun findZipLayout(
        length: Long,
        readAt: (Long, Int) -> ByteArray
    ): ZipLayout? = findZipLayout(length, ZIP_TAIL_SCAN_EXTENDED, readAt)

    internal fun findZipLayout(
        length: Long,
        tailLimit: Int,
        readAt: (Long, Int) -> ByteArray
    ): ZipLayout? {
        if (length < 22 || tailLimit < 22) return null
        try {
            // 每次最多读取约 64 KiB，相邻窗口重叠 21 字节，覆盖跨窗口的 22 字节 EOCD。
            val lowerBound = (length - tailLimit).coerceAtLeast(0L)
            var end = length
            var eocd: EocdFields?
            while (true) {
                val size = minOf(end - lowerBound, ZIP_TAIL_SCAN_STANDARD.toLong()).toInt()
                eocd = findEocd(end, size, readAt)
                if (eocd != null) break
                if (end - size == lowerBound) return null
                end -= size - 21
            }
            // 分卷 ZIP（EOCD 记录的分卷号 > 0）交给 zip4j 的分卷逻辑处理
            if (eocd.diskNumber > 0 || eocd.cdStartDisk > 0) return null

            val cdSize: Long
            val cdOffset: Long
            val cdActual: Long
            val entryCount: Long
            // ZIP64 locator 紧邻普通 EOCD；有些工具即便普通 EOCD 字段没填 0xFFFFFFFF，
            // 也会带 zip64 EOCD record + locator（中央目录与 EOCD 之间多出 76 字节），
            // 必须按 zip64 record 计算中央目录实际结束位置
            val locatorAbs = eocd.eocdAbs - 20
            val hasZip64Locator = locatorAbs >= 0 && run {
                val loc = readAt(locatorAbs, 20)
                loc.size >= 20 && hasSig(loc, 0, 0x50, 0x4B, 0x06, 0x07)
            }
            val sentinel64 = eocd.cdSize == 0xFFFFFFFFL || eocd.cdOffset == 0xFFFFFFFFL
            if (sentinel64 || hasZip64Locator) {
                if (!hasZip64Locator) return null
                val searchLen = minOf(locatorAbs, 64L * 1024).toInt()
                val before = readAt(locatorAbs - searchLen, searchLen)
                if (before.size < searchLen) return null
                var recRel = -1
                for (i in searchLen - 56 downTo 0) {
                    if (hasSig(before, i, 0x50, 0x4B, 0x06, 0x06)) {
                        val size = readU64(before, i + 4)
                        if (size >= 44 && i + 12L + size == searchLen.toLong()) {
                            recRel = i
                            break
                        }
                    }
                }
                if (recRel < 0) return null
                entryCount = readU64(before, recRel + 32)
                if (readU64(before, recRel + 24) != entryCount) return null
                cdSize = readU64(before, recRel + 40)
                cdOffset = readU64(before, recRel + 48)
                val recordAbs = locatorAbs - searchLen + recRel
                cdActual = recordAbs - cdSize
            } else {
                if (eocd.diskEntries != eocd.totalEntries) return null
                entryCount = eocd.totalEntries.toLong()
                cdSize = eocd.cdSize
                cdOffset = eocd.cdOffset
                cdActual = eocd.eocdAbs - cdSize
            }
            if (cdSize < 0 || cdOffset < 0 || cdActual < 0 || cdActual >= length) return null
            if (entryCount <= 0 || entryCount > cdSize / 46L) return null
            val shift = cdActual - cdOffset
            if (shift < 0 || shift >= length) return null

            // 校验：真实位置确实是中央目录头，移位后的 ZIP 起点确实是本地文件头
            val check = readAt(cdActual, 4)
            if (check.size < 4 || !hasSig(check, 0, 0x50, 0x4B, 0x01, 0x02)) return null
            val check2 = readAt(shift, 4)
            if (check2.size < 4 || !hasSig(check2, 0, 0x50, 0x4B, 0x03, 0x04)) return null

            val zipEnd = eocd.eocdAbs + 22 + eocd.commentLen
            if (zipEnd > length) return null
            return ZipLayout(shift, zipEnd, cdActual, cdSize, entryCount)
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * 检测 ZIP 前面拼接了其他数据的情况（如 MP4 视频/自解压程序后面附带的 ZIP）：
     * 根据 EOCD 里的中央目录大小与偏移量算出前置数据长度，
     * 若校验通过则把 ZIP 段复制到临时文件，返回该临时文件；否则返回 null。
     */
    internal fun normalizeZipWithPrefix(archive: File): File? {
        val layout = findZipLayout(archive) ?: return null
        if (layout.shift == 0L) return null
        val parent = archive.parentFile ?: return null
        val out = File(parent, "zip_slice_${System.nanoTime()}.tmp")
        return try {
            RandomAccessFile(archive, "r").use { src ->
                src.seek(layout.shift)
                out.outputStream().buffered(256 * 1024).use { os ->
                    val buf = ByteArray(256 * 1024)
                    var remaining = layout.zipEnd - layout.shift
                    while (remaining > 0) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = src.read(buf, 0, toRead)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            if (out.length() < 22) {
                out.delete()
                null
            } else {
                out
            }
        } catch (_: Exception) {
            out.delete()
            null
        }
    }

    private const val ZIP_METHOD_XZ = 95
    private const val ZIP_METHOD_LZMA = 14

    /** ZIP 方法 14（LZMA）：raw 流开头是 2 字节版本 + 2 字节属性长度 + 5 字节 LZMA 属性（1 字节 props + 4 字节字典大小），之后是 LZMA 原始流 */
    private fun openZipLzmaStream(raw: InputStream, entry: ZipArchiveEntry): InputStream {
        val head = ByteArray(4)
        var off = 0
        while (off < 4) {
            val n = raw.read(head, off, 4 - off)
            if (n < 0) throw IllegalStateException("LZMA 条目头部不完整：${entry.name}")
            off += n
        }
        val propsSize = (head[2].toInt() and 0xFF) or ((head[3].toInt() and 0xFF) shl 8)
        if (propsSize != 5) throw IllegalStateException("不支持的 LZMA 属性长度：$propsSize")
        val props = ByteArray(5)
        off = 0
        while (off < 5) {
            val n = raw.read(props, off, 5 - off)
            if (n < 0) throw IllegalStateException("LZMA 条目属性不完整：${entry.name}")
            off += n
        }
        val propsByte = props[0]
        val dictSize = (props[1].toInt() and 0xFF) or
            ((props[2].toInt() and 0xFF) shl 8) or
            ((props[3].toInt() and 0xFF) shl 16) or
            ((props[4].toInt() and 0xFF) shl 24)
        val needed = LZMAInputStream.getMemoryUsage(dictSize, propsByte)
        if (needed > decoderMemoryLimitKiB) {
            throw org.tukaani.xz.MemoryLimitException(needed, decoderMemoryLimitKiB)
        }
        // ZIP 规范要求 LZMA 流带结束标记，传 -1 让解压流按结束标记读取
        return LZMAInputStream(raw, -1L, propsByte, dictSize)
    }

    /** 验证条目解压后的长度和 CRC，超过声明长度的数据不会写入目标。 */
    internal fun copyZipEntry(
        name: String, input: InputStream, output: OutputStream, expected: Long, expectedCrc: Long?,
        buffer: ByteArray, onBytes: (Long) -> Unit
    ) {
        val crc = CRC32()
        var size = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > expected - size) throw IOException("ZIP 条目长度异常：$name")
            output.write(buffer, 0, n)
            if (expectedCrc != null) crc.update(buffer, 0, n)
            size += n
            onBytes(size)
        }
        if (size != expected || expectedCrc != null && crc.value != expectedCrc) {
            throw IOException("ZIP 条目大小或 CRC 校验失败：$name")
        }
    }

    /** 所有 ZIP 解码器共用同一套输出、进度与完整性检查。 */
    private class ZipWriter(
        private val destDir: File,
        private val total: Long,
        private val onBytes: ((Long, Long) -> Unit)?,
        private val progress: (Int, String) -> Unit,
        private val selection: EntrySelection?
    ) {
        private val buffer = ByteArray(64 * 1024)
        private var complete = true
        private var done = 0L
        private var hasContent = false
        private var previous = -1

        fun include(name: String, size: Long, crc: Long) = selection?.include(name, size, crc) ?: true

        fun directory(name: String) {
            if (selection != null) return
            val dir = safeResolve(destDir, name)
            if (dir == null || !dir.isDirectory && !dir.mkdirs()) complete = false
            else if (dir != destDir.canonicalFile) hasContent = true
        }

        fun write(name: String, input: InputStream, expected: Long, expectedCrc: Long?): Boolean {
            val target = safeResolve(destDir, name)
            if (target == null || target.exists()) {
                complete = false
                return false
            }
            target.parentFile?.mkdirs()
            val before = done
            target.outputStream().buffered().use { output ->
                copyZipEntry(name, input, output, expected, expectedCrc, buffer) { size ->
                    done = before + size
                    onBytes?.invoke(done, total)
                    val percent = (done * 100 / total.coerceAtLeast(1)).toInt().coerceIn(0, 99)
                    if (percent != previous) {
                        previous = percent
                        progress(percent, name)
                    }
                }
            }
            hasContent = true
            return true
        }

        fun finish(): Boolean {
            selection?.verify()
            if (!hasContent) throw IOException("压缩包内没有可解压的内容")
            progress(100, "")
            return complete && done == total
        }
    }

    /** 除常规解码外，支持 ZIP 方法 95（XZ）和 14（LZMA）。 */
    private fun extractZipByCommonsZipFile(
        archive: File,
        writer: ZipWriter,
        charset: java.nio.charset.Charset?,
        entryCount: Long
    ) {
        CommonsZipFile.builder().setFile(archive).setCharset(charset ?: Charsets.UTF_8).get().use { zip ->
            var count = 0L
            for (entry in zip.entries) {
                count++
                if (entry.isDirectory) {
                    writer.directory(entry.name)
                    continue
                }
                if (!writer.include(entry.name, entry.size, entry.crc)) continue
                fun raw() = BufferedInputStream(zip.getRawInputStream(entry)
                    ?: throw IOException("无法读取压缩条目：${entry.name}"))
                val input = when (entry.method) {
                    ZIP_METHOD_XZ -> XZCompressorInputStream(raw(), true, decoderMemoryLimitKiB)
                    ZIP_METHOD_LZMA -> openZipLzmaStream(raw(), entry)
                    else -> zip.getInputStream(entry)
                }
                input.use { writer.write(entry.name, it, entry.size, entry.crc) }
            }
            if (count != entryCount) throw IOException("ZIP 中央目录不完整")
        }
    }

    /** zip4j 负责分卷、密码验证及 AES 身份验证。 */
    private fun extractZip4j(
        archive: File,
        password: String?,
        destDir: File,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?,
        expectedCount: Long? = null,
        selection: EntrySelection? = null
    ): Boolean {
        val zip = ZipFile(archive)
        if (charset != null) zip.setCharset(charset)
        if (!password.isNullOrEmpty()) zip.setPassword(password.toCharArray())
        val headers = zip.fileHeaders
        if (selection == null && password.isNullOrEmpty() && headers.any { !it.isDirectory && it.isEncrypted }) {
            throw ArchivePasswordRequired()
        }
        if (expectedCount != null && headers.size.toLong() != expectedCount) throw IOException("ZIP 中央目录不完整")
        val total = headers.sumOf { if (it.isDirectory) 0L else it.uncompressedSize }
        val writer = ZipWriter(destDir, selection?.bytes ?: total, onBytes, onProgress, selection)
        for (header in headers) {
            if (header.isDirectory) {
                writer.directory(header.fileName)
            } else if (writer.include(header.fileName, header.uncompressedSize, header.crc)) {
                if (header.isEncrypted && password.isNullOrEmpty()) throw ArchivePasswordRequired()
                // zip4j 维护所有打开过的输入流，逐条释放。AE-2 的 CRC 字段未使用。
                val crc = if (header.aesExtraDataRecord?.aesVersion == AesVersion.TWO) null else header.crc
                zip.use {
                    writer.write(header.fileName, it.getInputStream(header), header.uncompressedSize, crc)
                }
            }
        }
        return writer.finish()
    }

    private fun extract7z(
        archive: File,
        password: String?,
        destDir: File,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        selection: EntrySelection? = null
    ): Boolean {
        val builder = SevenZFile.builder().setMaxMemoryLimitKb(decoderMemoryLimitKiB).setFile(archive)
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (pwd != null) builder.setPassword(pwd.toCharArray())

        builder.get().use { sz ->
            val total = (selection?.bytes ?: sz.entries.sumOf { it.size }).coerceAtLeast(1L)
            val buf = ByteArray(64 * 1024)
            var done = 0L
            var previous = -1
            var complete = true
            while (true) {
                val entry = sz.nextEntry ?: break
                if (selection != null && (entry.isDirectory || !selection.include(entry.name, entry.size))) continue
                val target = safeResolve(destDir, entry.name)
                if (target == null || (!entry.isDirectory && target.exists())) {
                    complete = false
                } else {
                    if (entry.isDirectory) {
                        if (!target.isDirectory && !target.mkdirs()) complete = false
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            var written = 0L
                            while (true) {
                                val n = sz.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                written += n
                                done += n
                                onBytes?.invoke(done, total)
                                val percent = (done * 100 / total).toInt().coerceIn(0, 99)
                                if (percent != previous) {
                                    previous = percent
                                    onProgress(percent, entry.name)
                                }
                            }
                            if (written != entry.size) throw IOException("7z 条目不完整：${entry.name}")
                        }
                    }
                }
            }
            selection?.verify()
            onProgress(100, "")
            return complete
        }
    }

    private fun extractRar(
        archive: File,
        password: String?,
        destDir: File,
        volumeFiles: List<File>,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val pwd = password?.takeIf { it.isNotEmpty() }
        val parts = volumeFiles.ifEmpty { listOf(archive) }
        val manager = OrderedVolumeManager(parts)
        val offsets = parts.runningFold(0L) { size, file -> size + file.length() }
        val options = ArchiveOptions.builder().apply {
            if (pwd != null) password(pwd)
            unrarCallback(object : UnrarCallback {
                private var last = -1
                override fun isNextVolumeReady(volume: Volume) = true

                override fun volumeProgressChanged(read: Long, total: Long) {
                    if (total <= 0) return
                    val index = manager.currentIndex
                    if (index in parts.indices) onBytes?.invoke(offsets[index] + read, offsets.last())
                    val percent = ((index * 100L + read * 100 / total) / parts.size).toInt().coerceIn(0, 99)
                    if (percent > last) {
                        last = percent
                        onProgress(percent, if (parts.size == 1) "" else "第 ${index + 1} / ${parts.size} 卷")
                    }
                }
            })
        }.build()
        val extracted = Junrar.extract(manager, destDir, options)
        // RAR4 读取不到下一卷时 junrar 仍可能返回已写入的文件，不能据此判定成功。
        if (manager.missingVolume) throw IOException("RAR 缺少下一分卷，请检查是否已下载全部分卷")
        // RAR4 加密包在密码错误/未提供密码时 junrar 可能不抛异常而是什么都不解，这里显式判定失败
        if (extracted.isEmpty()) {
            if (pwd != null && ArchiveProbe(archive, ArchiveFormat.RAR, parts).use { it.isEncrypted() }) {
                throw ArchivePasswordRequired()
            }
            throw IllegalStateException("未解出任何文件，请检查压缩包和分卷是否完整")
        }
        onProgress(100, "")
        return manager.usedAllVolumes
    }

    private fun extractTar(
        archive: File,
        destDir: File,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        selection: EntrySelection? = null
    ): Boolean {
        val length = archive.length().coerceAtLeast(1L)
        var complete = true
        var previous = -1
        val buffer = ByteArray(64 * 1024)
        // 只在库读取记录头时计数。物理 EOF 也会被库当作结束，文件内容中的零块则不能算结束块。
        // 以单条记录为块，防止库跳过第二个结束块之后的填充，留给下方逐段核对。
        val raw = BufferedInputStream(archive.inputStream())
        var endBlocks = 0
        val input = object : TarArchiveInputStream(raw, 512) {
            override fun isEOFRecord(record: ByteArray?): Boolean {
                val end = super.isEOFRecord(record)
                if (end && record != null) endBlocks++
                return end
            }
        }
        input.use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (!entry.isCheckSumOK) throw IOException("TAR 头部校验失败：${entry.name}")
                if (selection != null) {
                    if (entry.isDirectory) continue
                    if (entry.isSymbolicLink || entry.isLink) {
                        selection.skipLink()
                        continue
                    }
                    if (!selection.include(entry.name, entry.size)) continue
                }
                val target = safeResolve(destDir, entry.name)
                if (entry.isSymbolicLink || entry.isLink || target == null || (!entry.isDirectory && target.exists())) {
                    complete = false
                } else if (entry.isDirectory) {
                    if (!target.isDirectory && !target.mkdirs()) complete = false
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out ->
                        copyOutput(tar, out, entry.realSize, buffer) {
                            onBytes?.invoke(tar.bytesRead, length)
                            val percent = (tar.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                            if (percent != previous) {
                                previous = percent
                                onProgress(percent, entry.name)
                            }
                        }
                    }
                }
            }
            if (endBlocks != 2) complete = false
            var checked = tar.bytesRead
            while (complete) {
                val n = raw.read(buffer)
                if (n < 0) break
                if ((0 until n).any { buffer[it] != 0.toByte() }) complete = false
                checked += n
                onBytes?.invoke(checked, length)
            }
        }
        selection?.verify()
        onProgress(100, "")
        return complete
    }

    private fun extractStreamArchive(
        archive: File,
        displayName: String,
        destDir: File,
        onBytes: ((Long, Long) -> Unit)?,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val inner = File.createTempFile("stream_", ".tmp", destDir)
        try {
            val length = archive.length().coerceAtLeast(1L)
            var previous = -1
            archive.inputStream().use { raw ->
                CompressorStreamFactory(true, decoderMemoryLimitKiB)
                    .createCompressorInputStream(raw.buffered())
                    .use { cin ->
                        inner.outputStream().use { out ->
                            copyOutput(cin, out, expected = null) {
                                val position = raw.channel.position()
                                onBytes?.invoke(position, length)
                                val percent = (position * 50 / length).toInt().coerceIn(0, 50)
                                if (percent != previous) {
                                    previous = percent
                                    onProgress(percent, displayName)
                                }
                            }
                        }
                    }
            }
            onProgress(50, displayName)

            val innerFormat = ArchivePreparer.sniffFormat(inner)
            if (innerFormat == ArchiveFormat.TAR) {
                return extractTar(inner, destDir, onBytes, { p, name -> onProgress(50 + p / 2, name) })
            } else {
                val name = VolumeResolver.streamFileName(displayName)
                val outFile = safeResolve(destDir, name)
                    ?: throw IllegalStateException("非法文件名：$name")
                outFile.parentFile?.mkdirs()
                check(!outFile.exists()) { "输出文件已存在：$name" }
                if (!inner.renameTo(outFile)) inner.copyTo(outFile)
                onProgress(100, name)
                return true
            }
        } finally {
            inner.delete()
        }
    }

    /** 把条目路径安全地解析到 destDir 内；越界则返回 null */
    fun safeResolve(destDir: File, entryName: String): File? {
        if (entryName.isBlank()) return null
        val normalized = entryName.replace('\\', '/').trimStart('/')
        val root = destDir.canonicalFile
        val target = File(root, normalized).canonicalFile
        val rootPath = root.path
        val targetPath = target.path
        return if (targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            target
        } else {
            null
        }
    }
}

/** 按给定顺序依次提供分卷文件（不依赖文件名推导下一卷） */
internal class OrderedVolumeManager(private val files: List<File>) : VolumeManager {
    private var nextIndex = 0
    var missingVolume = false
        private set
    val usedAllVolumes get() = nextIndex == files.size
    val currentIndex get() = (nextIndex - 1).coerceAtLeast(0)

    override fun nextVolume(archive: Archive, lastVolume: Volume?): Volume? {
        if (nextIndex >= files.size) {
            missingVolume = true
            return null
        }
        return FileVolume(archive, files[nextIndex++])
    }
}
