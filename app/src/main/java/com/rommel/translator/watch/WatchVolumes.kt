package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ArchivePreparer
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 只对已稳定的候选做局部读取。无法识别或无法随机读取时仍由原解压流程核对。 */
internal class WatchVolumes {
    // 文档 ID 只在所属提供方内有效。每个监听目录各自保留仍可见的缺卷组。
    private val incomplete = mutableSetOf<String>()

    fun retain(groups: List<WatchGroup>) {
        if (incomplete.isNotEmpty()) incomplete.retainAll(groups.mapTo(hashSetOf()) { it.fingerprint })
    }

    fun needsMore(group: WatchGroup, open: (Int) -> FileInputStream?): Boolean {
        if (group.fingerprint in incomplete) return true
        if (!probe(group, open)) return false
        incomplete.add(group.fingerprint)
        return true
    }

    private fun probe(group: WatchGroup, open: (Int) -> FileInputStream?): Boolean {
        val parts = group.parts
        val numeric = parts.size > 1 && WatchPlanner.groupKey(parts.first().name).startsWith("num:")
        if (!numeric && group.format != ArchiveFormat.ZIP) return false
        try {
            if (!numeric) {
                // .zip 本身是 .z01 系列的最后一卷，可能在其他卷之前下载完成。
                val tail = readTail(parts, parts.lastIndex, ArchiveExtractor.ZIP_TAIL_SCAN_STANDARD, open) ?: return false
                val count = ArchivePreparer.zipDiskCount(tail)
                return count > parts.size && count != 65_536 // ZIP64 的占位值
            }
            if (parts.first().size < 32) return false
            val head = ByteArray(32)
            open(0)?.use { DataInputStream(it).readFully(head) } ?: return false
            return when (ArchivePreparer.sniffFormat(head)) {
                ArchiveFormat.SEVEN_Z -> {
                    if (!ArchivePreparer.validSevenZStart({ _, _ -> head }, 0)) return false
                    val header = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                    val offset = header.getLong(12)
                    val size = header.getLong(20)
                    val available = parts.fold(0L) { sum, part -> Math.addExact(sum, part.size) } - 32
                    offset >= 0 && size > 0 && (offset > available || size > available - offset)
                }
                ArchiveFormat.ZIP -> {
                    val tail = readTail(parts, 0, ArchiveExtractor.ZIP_TAIL_SCAN_EXTENDED, open) ?: return false
                    !ArchiveExtractor.hasZipEnd(tail)
                }
                else -> false
            }
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        } catch (_: ArithmeticException) {
            return false
        }
    }

    /** 只拼接尾部窗口，限制一次探测打开的卷数。窗口不完整时不据此判缺卷。 */
    private fun readTail(
        parts: List<WatchFile>, first: Int, limit: Int, open: (Int) -> FileInputStream?
    ): ByteArray? {
        val length = parts.subList(first, parts.size).fold(0L) { sum, part -> Math.addExact(sum, part.size) }
        val tail = ByteArray(minOf(limit.toLong(), length).toInt())
        var remaining = tail.size
        for (index in parts.lastIndex downTo maxOf(first, parts.size - 4)) {
            val size = parts[index].size
            val count = minOf(remaining.toLong(), size).toInt()
            remaining -= count
            open(index)?.use {
                it.channel.position(size - count)
                DataInputStream(it).readFully(tail, remaining, count)
            } ?: return null
            if (remaining == 0) return tail
        }
        return null
    }
}
