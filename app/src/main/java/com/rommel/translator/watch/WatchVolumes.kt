package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ArchivePreparer
import com.rommel.translator.archive.DirectZip
import com.rommel.translator.archive.VolumeResolver
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** 只对已稳定的候选做局部读取。无法识别或无法随机读取时仍由原解压流程核对。 */
internal class WatchVolumes {
    private enum class State { COMPLETE, MISSING, WRITING, UNKNOWN }

    // 只有确定缺卷时才缓存。预分配文件可能在不改变大小、时间的情况下填好尾部。
    private val incomplete = mutableSetOf<String>()

    fun retain(groups: List<WatchGroup>) {
        if (incomplete.isNotEmpty()) incomplete.retainAll(groups.mapTo(hashSetOf()) { it.fingerprint })
    }

    /** 只给已核对 ZIP 中央目录或 7z 下一头部及其 CRC 的包缩短等待时间。 */
    fun complete(group: WatchGroup, open: (Int) -> FileInputStream?) =
        probe(group, open, quick = true) == State.COMPLETE

    fun needsMore(group: WatchGroup, open: (Int) -> FileInputStream?): Boolean {
        if (VolumeResolver.mixedSevenKey(group.parts.map { it.name }) != null)
            return !complete(group, open)
        if (group.fingerprint in incomplete) return true
        return when (probe(group, open, quick = false)) {
            State.MISSING -> { incomplete.add(group.fingerprint); true }
            State.WRITING -> true
            else -> false
        }
    }

    private fun probe(group: WatchGroup, open: (Int) -> FileInputStream?, quick: Boolean): State {
        val parts = group.parts
        val numeric = parts.size > 1 && WatchPlanner.groupKey(parts.first().name).startsWith("num:")
        if (!numeric && group.format != ArchiveFormat.ZIP && group.format != ArchiveFormat.SEVEN_Z)
            return State.UNKNOWN
        try {
            if (!numeric && group.format == ArchiveFormat.ZIP) {
                if (quick) {
                    if (parts.size != 1) return State.UNKNOWN
                    val size = parts.single().size
                    val layout = open(0)?.use {
                        if (it.channel.size() != size) return State.WRITING
                        DirectZip.layout(it.channel, size)
                    } ?: return State.UNKNOWN
                    return if (layout.zipEnd == size && layout.shift == 0L) State.COMPLETE else State.UNKNOWN
                }
                // .zip 也可能是 .z01 系列的最后一卷，尾卷先到时检查卷数。
                val tail = readTail(parts, parts.lastIndex, ArchiveExtractor.ZIP_TAIL_SCAN_STANDARD, open)
                    ?: return State.UNKNOWN
                val count = ArchivePreparer.zipDiskCount(tail)
                if (count > parts.size && count != 65_536) return State.MISSING
                if (count != 0 || parts.size != 1 || ArchiveExtractor.hasZipEnd(tail)) return State.UNKNOWN
                // 没有目录尾标记的普通 PK 文件继续等，不把一次暂时停写记成解压失败。
            }
            if (parts.first().size < 4) return State.UNKNOWN
            val head = ByteArray(minOf(32L, parts.first().size).toInt())
            open(0)?.use { DataInputStream(it).readFully(head) } ?: return State.UNKNOWN
            return when (ArchivePreparer.sniffFormat(head)) {
                ArchiveFormat.SEVEN_Z -> {
                    if (head.size < 32) return State.WRITING
                    if (!ArchivePreparer.validSevenZStart({ _, _ -> head }, 0)) return State.UNKNOWN
                    val header = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                    val offset = header.getLong(12)
                    val size = header.getLong(20)
                    val available = parts.fold(0L) { sum, part -> Math.addExact(sum, part.size) } - 32
                    if (offset < 0 || size <= 0) return State.UNKNOWN
                    if (offset > available || size > available - offset) return State.MISSING
                    if (offset != available - size || size > 1_048_576L) return State.UNKNOWN
                    val tail = readTail(parts, 0, size.toInt(), open) ?: return State.UNKNOWN
                    if (CRC32().apply { update(tail) }.value.toInt() == header.getInt(28)) State.COMPLETE
                    else State.WRITING
                }
                ArchiveFormat.ZIP -> {
                    if (quick) return State.UNKNOWN
                    val tail = readTail(parts, 0, ArchiveExtractor.ZIP_TAIL_SCAN_EXTENDED, open)
                        ?: return State.UNKNOWN
                    if (ArchiveExtractor.hasZipEnd(tail)) State.UNKNOWN else State.WRITING
                }
                else -> State.UNKNOWN
            }
        } catch (_: IOException) {
            return State.UNKNOWN
        } catch (_: SecurityException) {
            return State.UNKNOWN
        } catch (_: ArithmeticException) {
            return State.UNKNOWN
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
