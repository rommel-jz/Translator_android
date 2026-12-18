package com.rommel.translator.archive

import android.content.Context
import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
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
        val all: List<PreviewEntry> = when (format) {
            ArchiveFormat.ZIP -> listZip(file)
            ArchiveFormat.RAR -> listRar(file, volumeFiles)
            ArchiveFormat.SEVEN_Z -> list7z(file, password)
            ArchiveFormat.TAR -> listTar(file)
            ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                listOf(PreviewEntry(VolumeResolver.baseName(displayName), -1L))
            ArchiveFormat.UNKNOWN -> throw IllegalStateException("无法识别的压缩格式")
        }
        return buildResult(all, limit)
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
        val charset = ZipNameEncoding.detect(file)
        val zf = ZipFile(file)
        if (charset != null) zf.setCharset(charset)
        return zf.fileHeaders.map { h ->
            PreviewEntry(
                name = h.fileName,
                size = h.uncompressedSize,
                isDirectory = h.isDirectory,
                encrypted = runCatching { h.isEncrypted }.getOrDefault(false)
            )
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
        val builder = SevenZFile.builder().setFile(file)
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
