package com.rommel.translator.archive

import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.RarFormat
import com.github.junrar.rarfile.HostSystem
import com.github.junrar.rarfile.rar5.Rar5BlockType
import com.github.junrar.rarfile.rar5.Rar5HashType
import com.github.junrar.rarfile.rar5.Rar5MainHeader
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CancellationException

internal fun rarSelectionOptions(password: String?): ArchiveOptions = ArchiveOptions.builder().apply {
    if (!password.isNullOrEmpty()) this.password(password)
    maxDictionarySize(minOf(ArchiveOptions.DEFAULT_MAX_DICTIONARY_SIZE, decoderMemoryLimitKiB * 1024L))
}.build()

/** 预览及正式提取都核对主头和文件头，避免把只下载了第一卷的包当成单卷。 */
internal fun Archive.canSelectRarEntries(): Boolean {
    if (hasBrokenHeaders()) return false
    val single = when (format) {
        RarFormat.RAR15 -> mainHeader?.let { !it.isMultiVolume && !it.isSolid } == true
        RarFormat.RAR50 -> {
            val blocks = headers.filterIsInstance<Rar5MainHeader>()
            val main = blocks.singleOrNull { it.rar5Type == Rar5BlockType.MAIN } ?: return false
            !main.isVolume && !main.isSolid && blocks.none { it.isNextVolume }
        }
        else -> false
    }
    return single && fileHeaders.none { entry ->
        entry.isSolid || entry.isSplitBefore || entry.isSplitAfter || entry.redirection != null ||
            (entry.hostOS == HostSystem.unix && (entry.fileAttr and 0xf000) == 0xa000) ||
            (!entry.isDirectory && (entry.isUnpSizeUnknown || entry.fullUnpackSize < 0 ||
                (!entry.hasFileCrc() && entry.hashType != Rar5HashType.BLAKE2)))
    }
}

internal fun extractSelectedRar(
    archive: File, password: String?, dest: File, selection: EntrySelection,
    onBytes: ((Long, Long) -> Unit)?, onProgress: (Int, String) -> Unit
): Boolean {
    val manager = OrderedVolumeManager(listOf(archive))
    Archive(manager, rarSelectionOptions(password)).use { rar ->
        check(rar.canSelectRarEntries()) { "此 RAR 不支持选择提取，请重新预览或整包解压" }
        var total = 0L
        var previous = -1
        for (entry in rar.fileHeaders) {
            if (entry.isDirectory) continue
            val name = entry.fileName
            val size = entry.fullUnpackSize
            if (!selection.include(name, size)) continue
            val target = ArchiveExtractor.safeResolve(dest, name)
            check(target != null && !target.exists()) { "所选文件路径无效或重复，无法提取 $name" }
            target.parentFile?.mkdirs()
            var written = 0L
            try {
                target.outputStream().buffered().use { output ->
                    // 同步提取让 junrar 的 CRC 或 BLAKE2 校验错误直接传回调用方。
                    rar.extractFile(entry, object : OutputStream() {
                        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            check(len <= size - written) { "RAR 条目大于预览大小" }
                            output.write(b, off, len)
                            written += len
                            total += len
                            onBytes?.invoke(total, selection.bytes)
                            val percent = (total * 100.0 / selection.bytes.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                            if (percent != previous) {
                                previous = percent
                                onProgress(percent, name)
                            }
                        }
                    })
                }
                check(written == size && !manager.missingVolume) { "RAR 条目不完整，请检查分卷" }
            } catch (e: Exception) {
                target.delete()
                throw generateSequence<Throwable>(e) { it.cause }.filterIsInstance<CancellationException>().firstOrNull() ?: e
            }
        }
        selection.verify()
    }
    onProgress(100, "")
    return true
}
