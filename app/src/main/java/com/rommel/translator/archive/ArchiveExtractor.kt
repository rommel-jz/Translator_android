package com.rommel.translator.archive

import com.github.junrar.Archive
import com.github.junrar.Junrar
import com.github.junrar.volume.FileVolume
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream as Zip4jInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.tukaani.xz.LZMAInputStream
import kotlinx.coroutines.CancellationException
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * 解压分发器：按嗅探出的格式调用对应引擎，把内容解到本地目录。
 * 所有输出路径都经过 canonicalPath 校验，防止目录穿越（Zip Slip）。
 */
object ArchiveExtractor {

    fun extract(
        archive: File,
        format: ArchiveFormat,
        displayName: String,
        password: String?,
        destDir: File,
        volumeFiles: List<File> = emptyList(),
        onProgress: (percent: Int, currentFile: String) -> Unit
    ) {
        destDir.mkdirs()

        var effectiveFile = archive
        var effectiveFormat = format
        var embeddedTemp: File? = null
        var effectiveVolumeFiles = volumeFiles

        val sniffed = ArchivePreparer.sniffFormat(archive)
        if (sniffed != null) {
            // 以文件头为准，不信扩展名（扩展名可能被改错）
            effectiveFormat = sniffed
        } else {
            // 文件头不是标准压缩包：先尝试「前置数据 + ZIP」（含 Zip64 / 尾部附加数据）
            val normalized = normalizeZipWithPrefix(archive)
            if (normalized != null) {
                try {
                    extractZip(normalized, password, destDir, onProgress)
                    return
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
        try {
            when (effectiveFormat) {
                ArchiveFormat.ZIP -> extractZip(effectiveFile, password, destDir, onProgress)
                ArchiveFormat.SEVEN_Z -> extract7z(effectiveFile, password, destDir, onProgress)
                ArchiveFormat.RAR -> extractRar(effectiveFile, password, destDir, effectiveVolumeFiles, onProgress)
                ArchiveFormat.TAR -> extractTar(effectiveFile, destDir, onProgress)
                ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                    extractStreamArchive(effectiveFile, displayName, destDir, onProgress)
                ArchiveFormat.UNKNOWN -> throw IllegalStateException("无法识别的压缩格式")
            }
        } finally {
            embeddedTemp?.delete()
        }
    }

    private fun extractZip(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        // 处理“ZIP 前面拼接了其他数据（如视频/图片/自解压程序）”的情况：切出真正的 ZIP 段
        val normalized = normalizeZipWithPrefix(archive)
        val zipSource = normalized ?: archive
        // 老 ZIP 文件名可能是 GBK / Shift_JIS，先检测再交给各引擎
        val nameCharset = ZipNameEncoding.detect(zipSource)
        try {
            val strategies: List<() -> Unit> = listOf(
                { extractZipByCentralDirectory(zipSource, password, destDir, onProgress, nameCharset) },
                { extractZipByCommonsZipFile(zipSource, destDir, onProgress, nameCharset) },
                { extractZipStreaming(zipSource, password, destDir, onProgress, nameCharset) },
                { extractZipByCommonsStream(zipSource, destDir, onProgress, nameCharset) },
                { extractZipByJdkStream(zipSource, destDir, onProgress, nameCharset) }
            )
            var lastError: Exception? = null
            for (strategy in strategies) {
                destDir.deleteRecursively()
                destDir.mkdirs()
                try {
                    strategy()
                    // “成功但 0 个文件”视为失败，继续尝试下一种方式
                    if (countFiles(destDir) > 0) return
                    lastError = IllegalStateException("压缩包内没有可解压的文件")
                } catch (e: CancellationException) {
                    // 用户取消：立即停止后续引擎尝试
                    throw e
                } catch (e: Exception) {
                    if (e.isDecoderMemoryLimit()) throw e
                    val lower = (e.message ?: "").lowercase()
                    // 密码问题不重试，直接报错
                    if (lower.contains("wrong password") || lower.contains("incorrect password") ||
                        lower.contains("密码")
                    ) {
                        throw e
                    }
                    lastError = e
                }
            }
            destDir.deleteRecursively()
            destDir.mkdirs()
            val raw = lastError?.message?.takeIf { it.isNotBlank() }
                ?: lastError?.javaClass?.simpleName
                ?: "未知错误"
            val diag = diagnoseZip(archive)
            throw IllegalStateException(if (diag.isEmpty()) raw else "$raw（$diag）")
        } finally {
            if (normalized != null && normalized != archive) normalized.delete()
        }
    }

    private const val ZIP_TAIL_SCAN_STANDARD = 65557
    private const val ZIP_TAIL_SCAN_EXTENDED = 1024 * 1024

    private data class EocdFields(
        val eocdAbs: Long,
        val diskNumber: Int,
        val cdStartDisk: Int,
        val commentLen: Int,
        val cdSize: Long,
        val cdOffset: Long
    )

    internal data class ZipLayout(val shift: Long, val zipEnd: Long)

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
                    commentLen = readU16(tail, i + 20),
                    cdSize = readU32(tail, i + 12),
                    cdOffset = readU32(tail, i + 16)
                )
            }
        }
        return null
    }

    private fun findZipLayout(archive: File): ZipLayout? {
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
    ): ZipLayout? {
        if (length < 22) return null
        try {
            // 每次最多读取约 64 KiB，相邻窗口重叠 21 字节，覆盖跨窗口的 22 字节 EOCD。
            val lowerBound = (length - ZIP_TAIL_SCAN_EXTENDED).coerceAtLeast(0L)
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
                cdSize = readU64(before, recRel + 40)
                cdOffset = readU64(before, recRel + 48)
                val recordAbs = locatorAbs - searchLen + recRel
                cdActual = recordAbs - cdSize
            } else {
                cdSize = eocd.cdSize
                cdOffset = eocd.cdOffset
                cdActual = eocd.eocdAbs - cdSize
            }
            if (cdSize < 0 || cdActual < 0 || cdActual >= length) return null
            val shift = cdActual - cdOffset
            if (shift < 0 || shift >= length) return null

            // 校验：真实位置确实是中央目录头，移位后的 ZIP 起点确实是本地文件头
            val check = readAt(cdActual, 4)
            if (check.size < 4 || !hasSig(check, 0, 0x50, 0x4B, 0x01, 0x02)) return null
            val check2 = readAt(shift, 4)
            if (check2.size < 4 || !hasSig(check2, 0, 0x50, 0x4B, 0x03, 0x04)) return null

            val zipEnd = minOf(length, eocd.eocdAbs + 22 + eocd.commentLen)
            return ZipLayout(shift, zipEnd)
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

    private fun countFiles(dir: File): Int = dir.walkTopDown().count { it.isFile }

    /** 检查 ZIP 文件结构，用于在失败时给出可读的诊断信息 */
    private fun diagnoseZip(archive: File): String {
        val parts = ArrayList<String>()
        val length = archive.length()
        val head = ByteArray(16)
        val n = runCatching { archive.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n >= 8 && head[4] == 0x66.toByte() && head[5] == 0x74.toByte() &&
            head[6] == 0x79.toByte() && head[7] == 0x70.toByte()
        ) {
            parts.add("文件开头是 MP4 视频数据")
        }
        if (n >= 4) {
            val sig = when {
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    head[2] == 0x03.toByte() && head[3] == 0x04.toByte() ->
                    "正常本地文件头"
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    head[2] == 0x05.toByte() && head[3] == 0x06.toByte() ->
                    "只有中央目录结束标记"
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    head[2] == 0x01.toByte() && head[3] == 0x02.toByte() ->
                    "从中央目录开始（可能缺少前面的分卷）"
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    head[2] == 0x07.toByte() && head[3] == 0x08.toByte() ->
                    "从数据描述符开始（可能缺少前面的分卷）"
                else -> "非标准 ZIP 文件头"
            }
            parts.add("文件头=$sig")
        }
        if (length >= 22) {
            val tailLen = minOf(length, 65557L).toInt()
            val tail = ByteArray(tailLen)
            val ok = runCatching {
                RandomAccessFile(archive, "r").use { raf ->
                    raf.seek(length - tailLen)
                    raf.readFully(tail)
                }
            }.isSuccess
            if (ok) {
                var found = false
                for (i in tailLen - 22 downTo 0) {
                    if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                    ) {
                        found = true
                        break
                    }
                }
                parts.add(if (found) "末尾有中央目录结束标记" else "末尾缺少中央目录结束标记（文件可能不完整）")
            }
        }
        return parts.joinToString("，")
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

    /** 用 Commons Compress 按中央目录随机读取（对 zip64 / 偏移异常兼容性更好，不支持加密；额外支持 XZ(95) / LZMA(14) 压缩方法） */
    private fun extractZipByCommonsZipFile(
        archive: File,
        destDir: File,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?
    ) {
        CommonsZipFile(archive, charset?.name() ?: "UTF-8").use { zf ->
            var totalBytes = 0L
            var totalCount = 0
            for (entry in zf.entries) {
                totalCount++
                if (!entry.isDirectory && entry.size > 0) totalBytes += entry.size
            }
            val buf = ByteArray(64 * 1024)
            var doneBytes = 0L
            var lastPercent = -1
            fun report(percent: Int, name: String) {
                val p = percent.coerceIn(0, 99)
                if (p != lastPercent) {
                    lastPercent = p
                    onProgress(p, name)
                }
            }
            zf.entries.asSequence().forEachIndexed { i, entry ->
                val target = safeResolve(destDir, entry.name)
                if (target != null) {
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        val encrypted = runCatching {
                            entry.generalPurposeBit?.usesEncryption() == true
                        }.getOrDefault(false)
                        val input: InputStream = when {
                            !encrypted && entry.method == ZIP_METHOD_XZ -> {
                                // ZIP 方法 95（XZ）：Commons Compress 不提供解压器，用 raw 流套 XZ 解压
                                val raw = zf.getRawInputStream(entry)
                                    ?: throw IllegalStateException("无法读取压缩条目：${entry.name}")
                                XZCompressorInputStream(BufferedInputStream(raw), false, decoderMemoryLimitKiB)
                            }
                            !encrypted && entry.method == ZIP_METHOD_LZMA -> {
                                // ZIP 方法 14（LZMA）：用 XZ for Java 的 LZMAInputStream 解压 raw 流
                                val raw = zf.getRawInputStream(entry)
                                    ?: throw IllegalStateException("无法读取压缩条目：${entry.name}")
                                openZipLzmaStream(BufferedInputStream(raw), entry)
                            }
                            else -> zf.getInputStream(entry)
                        }
                        input.use { ins ->
                            target.outputStream().buffered().use { out ->
                                    while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    doneBytes += n
                                    if (totalBytes > 0) {
                                        report((doneBytes * 100 / totalBytes).toInt(), entry.name)
                                    }
                                }
                            }
                        }
                    }
                }
                if (totalBytes <= 0) {
                    report((i + 1) * 100 / totalCount, entry.name)
                }
            }
            onProgress(100, "")
        }
    }

    /** 用 Commons Compress 流式读取本地文件头 */
    private fun extractZipByCommonsStream(
        archive: File,
        destDir: File,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?
    ) {
        val length = archive.length().coerceAtLeast(1L)
        val counting = CountingFileInputStream(archive)
        ZipArchiveInputStream(counting, charset?.name() ?: "UTF-8").use { zis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zis.nextZipEntry ?: break
                val name = entry.name
                val target = safeResolve(destDir, name)
                if (target != null) {
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val p = (counting.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, name)
            }
        }
        onProgress(100, "")
    }

    /** 最后的兜底：JDK 自带 ZipInputStream（纯 deflate/store，无加密） */
    private fun extractZipByJdkStream(
        archive: File,
        destDir: File,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?
    ) {
        val length = archive.length().coerceAtLeast(1L)
        val counting = CountingFileInputStream(archive)
        java.util.zip.ZipInputStream(counting, charset ?: Charsets.UTF_8).use { zis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                val target = safeResolve(destDir, name)
                if (target != null) {
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val p = (counting.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, name)
            }
        }
        onProgress(100, "")
    }

    private fun extractZipByCentralDirectory(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?
    ) {
        val zipFile = ZipFile(archive)
        if (charset != null) zipFile.setCharset(charset)
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (zipFile.isEncrypted) {
            if (pwd == null) throw IllegalStateException("压缩包已加密，请输入密码")
            zipFile.setPassword(pwd.toCharArray())
        }
        val headers = zipFile.fileHeaders
        val total = headers.size.coerceAtLeast(1)
        headers.forEachIndexed { i, header ->
            val target = safeResolve(destDir, header.fileName)
            if (target != null) {
                if (header.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    zipFile.extractFile(header, destDir.absolutePath)
                }
            }
            onProgress((i + 1) * 100 / total, header.fileName)
        }
    }

    /** 流式解压：按本地文件头顺序读取，不依赖中央目录，兼容中央目录损坏/偏移异常的 ZIP */
    private fun extractZipStreaming(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit,
        charset: java.nio.charset.Charset?
    ) {
        val length = archive.length().coerceAtLeast(1L)
        val pwd = password?.takeIf { it.isNotEmpty() }?.toCharArray()
        val counting = CountingFileInputStream(archive)
        Zip4jInputStream(counting, pwd, charset ?: Charsets.UTF_8).use { zis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val header = zis.nextEntry ?: break
                val name = header.fileName
                val target = safeResolve(destDir, name)
                if (target != null) {
                    if (header.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val p = (counting.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, name)
            }
        }
        onProgress(100, "")
    }

    private class CountingFileInputStream(file: File) : FileInputStream(file) {
        var bytesRead: Long = 0
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }

    private fun extract7z(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val builder = SevenZFile.builder().setMaxMemoryLimitKb(decoderMemoryLimitKiB).setFile(archive)
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (pwd != null) builder.setPassword(pwd.toCharArray())

        builder.get().use { sz ->
            val total = sz.entries.count().coerceAtLeast(1)
            val buf = ByteArray(64 * 1024)
            var i = 0
            while (true) {
                val entry = sz.nextEntry ?: break
                val target = safeResolve(destDir, entry.name)
                if (target != null) {
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            while (true) {
                                val n = sz.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                i++
                onProgress((i * 100 / total).coerceIn(0, 100), entry.name)
            }
        }
    }

    private fun extractRar(
        archive: File,
        password: String?,
        destDir: File,
        volumeFiles: List<File>,
        onProgress: (Int, String) -> Unit
    ) {
        val pwd = password?.takeIf { it.isNotEmpty() }
        val extracted: List<File> = if (volumeFiles.size > 1) {
            val manager = OrderedVolumeManager(volumeFiles)
            if (pwd != null) Junrar.extract(manager, destDir, pwd) else Junrar.extract(manager, destDir)
        } else {
            if (pwd != null) Junrar.extract(archive, destDir, pwd) else Junrar.extract(archive, destDir)
        }
        // RAR4 加密包在密码错误/未提供密码时 junrar 可能不抛异常而是什么都不解，这里显式判定失败
        if (extracted.isEmpty()) {
            throw IllegalStateException("解压失败：可能密码错误、缺少分卷或压缩包已损坏")
        }
        onProgress(100, "")
    }

    private fun extractTar(
        archive: File,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val length = archive.length().coerceAtLeast(1L)
        TarArchiveInputStream(BufferedInputStream(archive.inputStream())).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                // 跳过符号链接/硬链接，避免解压到目录外
                if (!entry.isSymbolicLink && !entry.isLink) {
                    val target = safeResolve(destDir, entry.name)
                    if (target != null) {
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().buffered().use { out -> tar.copyTo(out) }
                        }
                    }
                }
                val p = (tar.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, entry.name)
            }
        }
        onProgress(100, "")
    }

    private fun extractStreamArchive(
        archive: File,
        displayName: String,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val inner = File(archive.parentFile ?: destDir, "stream_inner.tmp")
        if (inner.exists()) inner.delete()
        try {
            CompressorStreamFactory(false, decoderMemoryLimitKiB)
                .createCompressorInputStream(BufferedInputStream(archive.inputStream()))
                .use { cin ->
                    inner.outputStream().buffered().use { out -> cin.copyTo(out) }
                }
            onProgress(50, displayName)

            val innerFormat = ArchivePreparer.sniffFormat(inner)
            if (innerFormat == ArchiveFormat.TAR) {
                extractTar(inner, destDir, onProgress)
            } else {
                val name = VolumeResolver.baseName(displayName)
                val outFile = safeResolve(destDir, name)
                    ?: throw IllegalStateException("非法文件名：$name")
                outFile.parentFile?.mkdirs()
                inner.copyTo(outFile, overwrite = true)
                onProgress(100, name)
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
    override fun nextVolume(archive: Archive, lastVolume: Volume?): Volume? {
        if (nextIndex >= files.size) return null
        return FileVolume(archive, files[nextIndex++])
    }
}
