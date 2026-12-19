package com.rommel.translator.archive

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

/** 只操作本次解压的私有暂存目录，保留内包。任何跳过项都由外层服务阻止自动清理。 */
internal object NestedExtractor {
    data class Result(val extracted: Int, val skipped: Int)

    private const val MAX_DEPTH = 2
    private const val MAX_ARCHIVES = 16
    private const val MAX_SCANNED = 20_000
    private const val MAX_ENTRIES = 10_000
    private const val RESERVE = 64L * 1024 * 1024
    private const val MAX_EXPANSION = 8L * 1024 * 1024 * 1024

    fun extract(outDir: File, onProgress: (String) -> Unit): Result =
        extract(outDir, outDir.usableSpace, onProgress)

    internal fun extract(outDir: File, freeBytes: Long, onProgress: (String) -> Unit): Result {
        val session = Session(freeBytes, onProgress)
        session.expand(outDir, 1)
        return Result(session.extracted, session.skipped)
    }

    private class Session(freeBytes: Long, private val onProgress: (String) -> Unit) {
        var extracted = 0
        var skipped = 0
        private var remaining = MAX_ARCHIVES
        private var entries = MAX_ENTRIES
        private var scanned = 0
        private var available = (freeBytes - RESERVE).coerceAtLeast(0L)

        fun expand(dir: File, depth: Int) {
            // 先扫描再写，防止当前遍历重复访问新目录。只保留少量待处理路径。
            val candidates = mutableListOf<File>()
            Files.walk(dir.toPath(), 64).use { paths ->
                for (path in paths.iterator()) {
                    if (++scanned > MAX_SCANNED) {
                        skipped++
                        return
                    }
                    if (scanned % 128 == 0) onProgress(dir.name)
                    if (Files.isSymbolicLink(path)) {
                        skipped++
                        continue
                    }
                    val file = path.toFile()
                    if (file.isDirectory) {
                        if (path.nameCount - dir.toPath().nameCount == 64) skipped++
                        continue
                    }
                    // 原包解出的所有文件还需要复制到用户目录。
                    if (depth == 1) available = (available - file.length()).coerceAtLeast(0L)
                    if (!VolumeResolver.isArchiveName(file.name)) {
                        // 内包只探测 512 字节文件头，不对成千上万的图片和说明文件做全量扫描。
                        if (!VolumeResolver.isProbeCandidate(file.name) || file.length() < 8) continue
                        if (ArchivePreparer.sniffFormat(file) == null) continue
                    }
                    if (candidates.size < MAX_ARCHIVES) candidates.add(file) else skipped++
                }
            }
            if (depth == 1) available = minOf(available / 2, MAX_EXPANSION) // 内包输出的暂存和最终写入
            for ((parent, files) in candidates.groupBy { it.parentFile }) {
                for (group in VolumeResolver.groupNames(files.map { it.name })) {
                    val name = group.names.first()
                    if (depth > MAX_DEPTH || remaining == 0 || entries == 0 || available < 4096 ||
                        group.names.size > 1 || VolumeResolver.isVolumePart(name)
                    ) {
                        skipped++
                        continue
                    }
                    remaining--
                    val archive = File(parent, name)
                    onProgress(name)
                    val output = try {
                        expandOne(archive)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null // 无法读取、需要密码、解码失败时保留原内包，继续其他任务。
                    }
                    if (output == null) {
                        skipped++
                    } else {
                        extracted++
                        expand(output, depth + 1)
                    }
                }
            }
        }

        private fun expandOne(archive: File): File? {
            val format = ArchivePreparer.sniffFormat(archive) ?: return null
            // 非完整 ZIP 不走仅供手动预览的流式兜底。
            val zip = if (format == ArchiveFormat.ZIP) ArchiveExtractor.findZipLayout(archive) ?: return null else null
            if (zip != null && zip.entryCount > entries) return null
            val info = ArchivePreviewer.list(archive, format, archive.name, null, limit = 1)
            val count = zip?.entryCount?.toInt() ?: info.totalCount
            if (count !in 1..entries || info.hasUnknownSize || info.entries.any { it.encrypted }) return null
            val needed = Math.addExact(info.totalSize, count * 4096L)
            if (needed > available) return null
            entries -= count
            available -= needed

            val base = VolumeResolver.baseName(archive.name) + "_extracted"
            var output = File(archive.parentFile, base)
            var i = 1
            while (output.exists()) output = File(archive.parentFile, "$base (${i++})")
            if (!output.mkdir()) return null
            var complete = false
            try {
                complete = ArchiveExtractor.extract(archive, format, archive.name, null, output) { _, _ ->
                    onProgress(archive.name)
                }
                return if (complete) output else null
            } finally {
                if (!complete) output.deleteRecursively()
            }
        }
    }
}
