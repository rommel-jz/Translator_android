package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * 把 SAF 选中的单文件或分卷按顺序合并/复制到一个本地临时文件，
 * 再通过文件头嗅探出真实格式（比扩展名更可靠）。
 */
object ArchivePreparer {

    private const val BUF = 256 * 1024

    data class Prepared(val file: File, val format: ArchiveFormat)

    fun prepare(
        context: Context,
        uris: List<Uri>,
        fallbackFormat: ArchiveFormat,
        workDir: File,
        onProgress: (Int) -> Unit
    ): Prepared {
        require(uris.isNotEmpty()) { "没有可读取的压缩包文件" }
        workDir.mkdirs()
        val tempFile = File(workDir, "archive.tmp")
        if (tempFile.exists()) tempFile.delete()

        val totalBytes = uris.sumOf { sizeOf(context, it) }.coerceAtLeast(1L)
        var copied = 0L
        var lastPercent = -1
        try {
            tempFile.outputStream().buffered(BUF).use { out ->
                for (uri in uris) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("无法读取文件：$uri")
                    input.use { ins ->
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
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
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
