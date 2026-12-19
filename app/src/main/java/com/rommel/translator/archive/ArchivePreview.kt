package com.rommel.translator.archive

import android.content.Context
import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import java.io.BufferedInputStream
import java.io.File

/** 预览条目 */
data class PreviewEntry(
    val name: String,
    val size: Long,
    val isDirectory: Boolean = false,
    val encrypted: Boolean = false
)

/** 解压前预览结果 */
data class ArchivePreview(
    val entries: List<PreviewEntry>,
    val totalCount: Int,
    val totalSize: Long,
    val truncated: Boolean,
    val hasUnknownSize: Boolean = false
)

/**
 * 解压前预览压缩包内容（只读取目录/条目信息，不解压文件内容）。
 * 纯 JVM 逻辑，便于单元测试。
 */
object ArchivePreviewer {

    fun list(
        file: File,
        format: ArchiveFormat,
        displayName: String,
        password: String?,
        volumeFiles: List<File> = emptyList(),
        limit: Int = 200
    ): ArchivePreview {
        var tempFile: File? = null
        try {
            var source = file
            var actualFormat = format
            val sniffed = ArchivePreparer.sniffFormat(file)
            if (sniffed == null && volumeFiles.isEmpty()) {
                // 前置数据伪装包（视频+ZIP、SFX+7z/RAR 等）：切出真正的压缩包再预览
                val normalized = ArchivePreparer.normalizeEmbedded(file)
                if (normalized != null) {
                    source = normalized.file
                    actualFormat = normalized.format
                    tempFile = normalized.file
                }
            } else if (sniffed != null) {
                actualFormat = sniffed
            }
            val all: List<PreviewEntry> = when (actualFormat) {
                ArchiveFormat.ZIP -> listZip(source)
                ArchiveFormat.RAR -> listRar(source, volumeFiles)
                ArchiveFormat.SEVEN_Z -> try {
                    list7z(source, password)
                } catch (e: Exception) {
                    if ((e.message ?: "").contains("Bad 7z signature", ignoreCase = true)) {
                        throw IllegalStateException(
                            "不是有效的 7z 文件（可能文件损坏、缺少分卷或实际是其他格式）"
                        )
                    }
                    throw e
                }
                ArchiveFormat.TAR -> listTar(source)
                ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                    listOf(PreviewEntry(VolumeResolver.baseName(displayName), -1L))
                ArchiveFormat.UNKNOWN ->
                    throw IllegalStateException("无法识别的压缩格式（文件头不是常见压缩格式，可能已损坏或为特殊伪装包）")
            }
            return buildResult(all, limit)
        } finally {
            tempFile?.delete()
        }
    }

    private fun buildResult(entries: List<PreviewEntry>, limit: Int): ArchivePreview {
        val files = entries.filter { !it.isDirectory }
        val totalSize = files.sumOf { if (it.size > 0) it.size else 0L }
        val hasUnknown = files.any { it.size < 0 }
        return ArchivePreview(
            entries = files.take(limit),
            totalCount = files.size,
            totalSize = totalSize,
            truncated = files.size > limit,
            hasUnknownSize = hasUnknown
        )
    }

    private fun listZip(file: File): List<PreviewEntry> {
        // 直接调用时也要兼容“前置数据 + ZIP”（zip4j 只会按 EOCD 的原始偏移找中央目录）
        val normalized = ArchiveExtractor.normalizeZipWithPrefix(file)
        val source = normalized ?: file
        try {
            val charset = ZipNameEncoding.detect(source)
            val errors = ArrayList<Exception>()

            // 1. zip4j 中央目录（信息最全）
            try {
                val zf = ZipFile(source)
                if (charset != null) zf.setCharset(charset)
                val headers = zf.fileHeaders
                return headers.map { h ->
                    PreviewEntry(
                        name = h.fileName,
                        size = h.uncompressedSize,
                        isDirectory = h.isDirectory,
                        encrypted = runCatching { h.isEncrypted }.getOrDefault(false)
                    )
                }
            } catch (e: Exception) {
                errors.add(e)
            }

            // 2. Commons Compress 随机读取中央目录（兼容 zip64 / 偏移异常）
            try {
                CommonsZipFile(source, charset?.name() ?: "UTF-8").use { zf ->
                    return zf.entries.asSequence().map { e ->
                        PreviewEntry(
                            name = e.name,
                            size = if (e.size >= 0) e.size else -1L,
                            isDirectory = e.isDirectory
                        )
                    }.toList()
                }
            } catch (e: Exception) {
                errors.add(e)
            }

            // 3. 流式读取本地文件头（中央目录损坏时兜底）
            try {
                val out = ArrayList<PreviewEntry>()
                val stream = BufferedInputStream(source.inputStream())
                ZipArchiveInputStream(stream, charset?.name() ?: "UTF-8").use { zis ->
                    while (true) {
                        val e = zis.nextZipEntry ?: break
                        out.add(
                            PreviewEntry(
                                name = e.name,
                                size = if (e.size >= 0) e.size else -1L,
                                isDirectory = e.isDirectory
                            )
                        )
                    }
                }
                if (out.isNotEmpty() || errors.isEmpty()) return out
            } catch (e: Exception) {
                errors.add(e)
            }

            throw IllegalStateException(
                errors.lastOrNull()?.message ?: errors.lastOrNull()?.javaClass?.simpleName
                    ?: "无法读取 ZIP 目录"
            )
        } finally {
            if (normalized != null && normalized != file) normalized.delete()
        }
    }

    private fun listRar(file: File, volumeFiles: List<File>): List<PreviewEntry> {
        val archive = if (volumeFiles.size > 1) {
            Archive(OrderedVolumeManager(volumeFiles), ArchiveOptions.builder().build())
        } else {
            Archive(file)
        }
        archive.use { rar ->
            return rar.fileHeaders.map { h ->
                PreviewEntry(
                    name = h.fileName,
                    size = if (h.isUnpSizeUnknown) -1L else h.fullUnpackSize,
                    isDirectory = h.isDirectory,
                    encrypted = h.isEncrypted
                )
            }
        }
    }

    private fun list7z(file: File, password: String?): List<PreviewEntry> {
        val builder = SevenZFile.builder().setMaxMemoryLimitKb(decoderMemoryLimitKiB).setFile(file)
        if (!password.isNullOrEmpty()) builder.setPassword(password.toCharArray())
        builder.get().use { sz ->
            return sz.entries.map { e ->
                PreviewEntry(
                    name = e.name,
                    size = if (e.size >= 0) e.size else -1L,
                    isDirectory = e.isDirectory
                )
            }
        }
    }

    private fun listTar(file: File): List<PreviewEntry> {
        val out = ArrayList<PreviewEntry>()
        TarArchiveInputStream(BufferedInputStream(file.inputStream())).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                out.add(PreviewEntry(e.name, if (e.size >= 0) e.size else -1L, e.isDirectory))
            }
        }
        return out
    }
}

/** 从 SAF 压缩包加载预览（必要时先整理分卷到缓存目录） */
object ArchivePreviewLoader {
    fun load(
        context: Context,
        archive: ArchiveFile,
        password: String?,
        limit: Int = 200
    ): ArchivePreview {
        val workDir = File(context.cacheDir, "preview_work").apply {
            deleteRecursively(); mkdirs()
        }
        try {
            val uris = archive.volumes.map { it.uri }.ifEmpty { listOf(archive.uri) }
            val prepared = ArchivePreparer.prepare(
                context, uris, archive.format, archive.name, workDir
            ) { }
            return ArchivePreviewer.list(
                prepared.file, prepared.format, archive.name, password,
                prepared.volumeFiles, limit
            )
        } finally {
            workDir.deleteRecursively()
        }
    }
}
