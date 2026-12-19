package com.rommel.translator.archive

import android.content.Context
import com.github.junrar.Archive
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** 预览条目 */
data class PreviewEntry(
    val name: String,
    val size: Long,
    val isDirectory: Boolean = false,
    val encrypted: Boolean = false,
    val index: Int = -1,
    /** 普通 ZIP 中央目录的内容校验值。旧任务和其他格式可能没有此字段。 */
    val zipCrc32: Long? = null
) {
    companion object {
        const val MAX_SELECTED = 500
        const val MAX_PATH_CHARS = 65536
    }
}

/** 解压前预览结果 */
data class ArchivePreview(
    val entries: List<PreviewEntry>,
    val totalCount: Int,
    val totalSize: Long,
    val truncated: Boolean,
    val hasUnknownSize: Boolean = false,
    val largestFile: Long = totalSize,
    val matchCount: Int = totalCount,
    val selectable: Boolean = false
)

/**
 * 解压前预览压缩包内容（只读取目录/条目信息，不解压文件内容）。
 * 纯 JVM 逻辑，便于单元测试。
 */
object ArchivePreviewer {

    /** 可定位的单文件直接读目录。返回 null 时流指针未移动，可继续走缓存路径。 */
    internal fun listSeekable(
        input: FileInputStream, expectedSize: Long, name: String, password: String?, limit: Int = 200,
        query: String = "", offset: Int = 0, apkOnly: Boolean = false
    ): ArchivePreview? {
        require(limit >= 0)
        val match = ArchivePreparer.seekableMatch(input, expectedSize, name) ?: return null
        val channel = input.channel
        val result = Collector(limit, query.trim(), offset, apkOnly)
        when (match.format) {
            ArchiveFormat.ZIP -> {
                val layout = ArchiveExtractor.findZipLayout(match.endExclusive) { offset, size ->
                    val buffer = ByteBuffer.allocate(size)
                    while (buffer.hasRemaining()) {
                        check(channel.read(buffer, offset + buffer.position()) > 0) { "ZIP 目录读取不完整" }
                    }
                    buffer.array()
                } ?: return null
                listZip(channel, layout, result)
            }
            ArchiveFormat.SEVEN_Z -> {
                if (match.start != 0L) return null
                list7z(SevenZFile.builder().setSeekableByteChannel(channel), password, result)
            }
            else -> return null
        }
        return result.build()
    }

    fun list(
        file: File,
        format: ArchiveFormat,
        displayName: String,
        password: String?,
        volumeFiles: List<File> = emptyList(),
        limit: Int = 200,
        query: String = "", offset: Int = 0, apkOnly: Boolean = false
    ): ArchivePreview {
        require(limit >= 0)
        val result = Collector(limit, query.trim(), offset, apkOnly)
        if (format == ArchiveFormat.ZIP && volumeFiles.size > 1) {
            // 原生 ZIP 分卷的末卷可从任意数据开始，不凭它的文件头推断格式。
            listSplitZip(file, result)
            return result.build()
        }
        var tempFile: File? = null
        try {
            var source = file
            var actualFormat = ArchivePreparer.sniffFormat(file)
            if (actualFormat == null && volumeFiles.isEmpty()) {
                // 带前缀的 ZIP 可直接按中央目录的绝对位置预览，无需复制整个压缩包。
                val layout = ArchiveExtractor.findZipLayout(file)
                if (layout != null) {
                    listZip(file, layout, result)
                    return result.build()
                }
                ArchivePreparer.normalizeEmbedded(file)?.let { normalized ->
                    source = normalized.file
                    actualFormat = normalized.format
                    tempFile = normalized.file
                }
            }
            when (actualFormat ?: format) {
                ArchiveFormat.ZIP -> {
                    val layout = ArchiveExtractor.findZipLayout(source)
                    if (layout != null) listZip(source, layout, result)
                    else listZipStream(source, result)
                }
                ArchiveFormat.RAR -> listRar(source, volumeFiles, password, result)
                ArchiveFormat.SEVEN_Z -> try {
                    list7z(SevenZFile.builder().setFile(source), password, result)
                } catch (e: Exception) {
                    if ((e.message ?: "").contains("Bad 7z signature", ignoreCase = true)) {
                        throw IllegalStateException(
                            "不是有效的 7z 文件（可能文件损坏、缺少分卷或实际是其他格式）"
                        )
                    }
                    throw e
                }
                ArchiveFormat.TAR -> listTar(source, result)
                ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                    result.add(-1L) { VolumeResolver.streamFileName(displayName) }
                ArchiveFormat.UNKNOWN ->
                    throw IllegalStateException("无法识别的压缩格式（文件头不是常见压缩格式，可能已损坏或为特殊伪装包）")
            }
            return result.build()
        } finally {
            tempFile?.delete()
        }
    }

    /** 只保留当前页，筛选结果始终携带在整包内的原始文件序号。 */
    private class Collector(
        private val limit: Int, private val query: String, private val offset: Int, private val apkOnly: Boolean
    ) {
        init { require(offset >= 0) }
        private val entries = ArrayList<PreviewEntry>()
        private var count = 0
        private var nextIndex = 0
        private var matches = 0
        private var totalSize = 0L
        private var largestFile = 0L
        private var hasUnknownSize = false
        var selectable = false

        // 旧版已保存的 TAR 文件序号包含链接；隐藏链接时仍保留它的位置。
        fun skipLink() { nextIndex++ }

        inline fun add(size: Long, encrypted: Boolean = false, zipCrc32: Long? = null, name: () -> String) {
            val index = nextIndex++
            count++
            if (size < 0) hasUnknownSize = true else totalSize = Math.addExact(totalSize, size)
            largestFile = maxOf(largestFile, size)
            if (query.isEmpty() && !apkOnly && (entries.size >= limit || matches < offset)) {
                matches++
                return
            }
            val path = name()
            if (apkOnly && !path.endsWith(".apk", true) || !path.contains(query, true)) return
            if (matches++ >= offset && entries.size < limit) {
                entries.add(PreviewEntry(path, size.coerceAtLeast(-1), encrypted = encrypted, index = index,
                    zipCrc32 = zipCrc32))
            }
        }

        fun build() = ArchivePreview(entries, count, totalSize, matches > entries.size, hasUnknownSize,
            largestFile, matches, selectable)
    }

    private fun listZip(file: File, layout: ArchiveExtractor.ZipLayout, result: Collector) {
        file.inputStream().use { listZip(it.channel, layout, result) }
    }

    private fun listZip(channel: FileChannel, layout: ArchiveExtractor.ZipLayout, result: Collector) {
        result.selectable = true
        val charset = ZipNameEncoding.detect(channel, layout)
        ZipCentralDirectory.visit(channel, layout) { entry ->
            if (!entry.isDirectory) result.add(entry.size, entry.encrypted,
                if (entry.encrypted) null else entry.crc) { entry.name(charset) }
            true
        }
    }

    /** .z01 + .zip 等原生分卷的中央目录可能跨盘，需要 zip4j 处理。 */
    private fun listSplitZip(file: File, result: Collector) {
        result.selectable = true
        ZipFile(file).use { zip ->
            for (entry in zip.fileHeaders) {
                if (!entry.isDirectory) result.add(entry.uncompressedSize, entry.isEncrypted,
                    if (entry.isEncrypted) null else entry.crc) { entry.fileName }
            }
        }
    }

    /** 没有可用中央目录时，仅用于预览本地文件头。 */
    private fun listZipStream(file: File, result: Collector) {
        ZipArchiveInputStream(file.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    result.add(entry.size, entry.generalPurposeBit.usesEncryption()) { entry.name }
                }
            }
        }
    }

    private fun listRar(file: File, volumeFiles: List<File>, password: String?, result: Collector) {
        val parts = volumeFiles.ifEmpty { listOf(file) }
        Archive(OrderedVolumeManager(parts), rarSelectionOptions(password)).use { rar ->
            result.selectable = parts.size == 1 && rar.canSelectRarEntries()
            for (entry in rar.fileHeaders) {
                if (entry.isDirectory) continue
                val size = if (entry.isUnpSizeUnknown) -1L else entry.fullUnpackSize
                result.add(size, entry.isEncrypted) { entry.fileName }
            }
        }
    }

    private fun list7z(builder: SevenZFile.Builder, password: String?, result: Collector) {
        result.selectable = true
        builder.setMaxMemoryLimitKb(decoderMemoryLimitKiB)
        if (!password.isNullOrEmpty()) builder.setPassword(password.toCharArray())
        builder.get().use { sz ->
            for (entry in sz.entries) {
                if (!entry.isDirectory) result.add(entry.size) { entry.name }
            }
        }
    }

    private fun listTar(file: File, result: Collector) {
        result.selectable = true
        TarArchiveInputStream(BufferedInputStream(file.inputStream())).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isDirectory) continue
                if (entry.isSymbolicLink || entry.isLink) result.skipLink()
                else result.add(entry.size) { entry.name }
            }
        }
    }
}

/** 从 SAF 压缩包加载预览（必要时先整理分卷到缓存目录） */
object ArchivePreviewLoader {
    @Synchronized
    fun load(
        context: Context,
        archive: ArchiveFile,
        password: String?,
        limit: Int = 200,
        query: String = "", offset: Int = 0, apkOnly: Boolean = false
    ): ArchivePreview {
        val workDir = File(context.cacheDir, "preview_work").apply {
            deleteRecursively(); mkdirs()
        }
        try {
            val uris = archive.volumes.map { it.uri }.ifEmpty { listOf(archive.uri) }
            val prepared = if (uris.size == 1) {
                val uri = uris.single()
                val size = ArchivePreparer.sizeOf(context, uri)
                val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取文件：$uri")
                stream.use { input ->
                    if (input is FileInputStream) {
                        ArchivePreviewer.listSeekable(input, size, archive.name, password, limit, query, offset, apkOnly)?.let { return it }
                    }
                    ArchivePreparer.prepareStreams(
                        listOf({ input }), listOf(size), archive.format, archive.name, workDir
                    ) { }
                }
            } else ArchivePreparer.prepare(
                context, uris, archive.format, archive.name, workDir
            ) { }
            return ArchivePreviewer.list(
                prepared.file, prepared.format, archive.name, password,
                prepared.volumeFiles, limit, query, offset, apkOnly
            )
        } finally {
            workDir.deleteRecursively()
        }
    }
}
