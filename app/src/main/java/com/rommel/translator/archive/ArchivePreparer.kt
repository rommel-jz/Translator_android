package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream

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

        val totalBytes = sizes.sum().coerceAtLeast(1L)
        var copied = 0L
        var lastPercent = -1
        val partFiles = ArrayList<File>()
        try {
            openers.forEachIndexed { index, open ->
                val part = File(workDir, "vol_$index.tmp")
                open().use { ins ->
                    part.outputStream().buffered(BUF).use { out ->
                        val buf = ByteArray(BUF)
                        while (true) {
                            val n = ins.read(buf)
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
                }
                partFiles.add(part)
            }
        } catch (e: Exception) {
            partFiles.forEach { it.delete() }
            throw e
        }

        if (partFiles.size == 1) {
            val single = partFiles[0]
            val format = sniffFormat(single) ?: fallbackFormat
            return Prepared(single, format)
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
        val format = sniffFormat(tempFile) ?: fallbackFormat
        return Prepared(tempFile, format)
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
