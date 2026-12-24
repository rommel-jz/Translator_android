package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveFixtures
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WatchCloudTest {
    @get:Rule val temp = TemporaryFolder()
    private val start = 10_000_000L
    private val ledger get() = WatchLedger(temp.root.resolve("ledger"))
    private fun file(name: String, time: Long = start - 100_000) = WatchFile(name, name, 1024, time)
    private fun batch(time: Long) = WatchScan(WatchPlanner.groups(listOf(
        file("528.7z(1).001", time), file("528.7z(1).002"),
        file("529.7z(1).001"), file("529.7z(1).002"), file("529.7z(2).002"),
        file("PE(2).zip"), file("old.zip", start - 7_200_000), file("mp4_hidden(1).mp4", time)
    ), "root"), null)

    @Test fun `下载中才开监听 同目录仍有写入时只补查最近的完整包 保留原件且不重放`() {
        val intake = WatchCatchUp()
        fun scan(time: Long) = WatchRound().candidates(batch(time), ledger, "", time, false,
            catchUp = intake, verified = { true })
        assertTrue(scan(start).isEmpty())
        val ready = scan(start + 5_000)
        assertEquals(listOf("529.7z(1)", "PE(2).zip"), ready.map { it.name })
        assertTrue(ready.all { it.keepFiles })
        ledger.markHandled(ready.map { it.fingerprint })
        assertTrue(scan(start + 12_000).isEmpty())
        assertTrue(scan(start + 60_000).isEmpty())
    }

    @Test fun `静止目录不开旧包 目录间不借用下载活动 核对失败不补解压`() {
        val intake = WatchCatchUp()
        val recent = WatchPlanner.groups(listOf(file("PE.zip")), "other")
        fun scan(now: Long, changed: Long, verify: Boolean) = WatchRound().candidates(
            WatchScan(batch(changed).groups + recent, null), ledger, "", now, false,
            catchUp = intake, verified = { verify })
        assertTrue(scan(start, start, true).isEmpty())
        assertTrue(scan(start + 6_000, start, true).isEmpty())
        assertTrue(scan(start + 12_000, start + 12_000, false).isEmpty())
        assertEquals(2, scan(start + 18_000, start + 18_000, true).size)
    }

    @Test fun `开清理前正在等待的下载继续处理 但不追溯清理`() {
        ledger.observe(emptyList(), start - 50_000)
        val groups = WatchPlanner.groups(listOf(file("PE(2).zip")))
        ledger.observe(groups, start)
        val ready = WatchRound().candidates(WatchScan(groups, null), ledger, "", start + 6_000, false,
            cleanupSince = start + 1_000, verified = { true })
        assertTrue(ready.single().keepFiles)
    }

    @Test fun `主动补查只恢复近期已核对的旧包 重新开启不重解`() {
        val intake = WatchCatchUp()
        val scan = WatchScan(WatchPlanner.groups(listOf(file("PE.zip"), file("old.zip", 10))), null)
        fun check(time: Long, scope: String, manual: Boolean) = WatchRound().candidates(
            scan, ledger, scope, time, false, catchUp = intake, checkRecent = manual, verified = { true })
        assertTrue(check(start, "first", false).isEmpty())
        assertTrue(check(start + 60_000, "first", false).isEmpty())
        val item = check(start + 65_000, "first", true).single()
        assertEquals("PE.zip", item.name)
        assertTrue(item.keepFiles)
        ledger.markHandled(listOf(item.fingerprint))
        assertTrue(check(start + 72_000, "restarted", true).isEmpty())
    }

    @Test fun `单 ZIP 只有文件头时即使稳定三十秒也不提交 原地补齐后重新核对`() {
        val zip = temp.newFile("PE.zip")
        ArchiveFixtures.writeZip(zip, mapOf("file" to ByteArray(8192)))
        val bytes = zip.readBytes()
        val group = WatchPlanner.groups(listOf(WatchFile("id", zip.name, zip.length(), start))).single()
        val probe = WatchVolumes()
        zip.writeBytes(bytes.copyOfRange(0, 45) + ByteArray(bytes.size - 45))
        assertTrue(probe.needsMore(group) { zip.inputStream() })
        zip.writeBytes(bytes)
        assertTrue(probe.complete(group) { zip.inputStream() })
        assertFalse(probe.needsMore(group) { zip.inputStream() })
    }

    @Test fun `下载器预分配大小不变 内容写入修改时间变化只影响这一包`() {
        val intake = WatchCatchUp()
        ledger.observe(emptyList(), start - 1_000)
        fun check(now: Long): Pair<List<WatchGroup>, List<String>> {
            val round = WatchRound()
            val scan = WatchScan(WatchPlanner.groups(listOf(
                file("PE(2).zip"), file("stream.mp4", now), file("528.7z(1).001", now),
                file("528.7z(1).002")
            )), null)
            return round.candidates(scan, ledger, "", now, false, catchUp = intake,
                verified = { it.name == "PE(2).zip" }) to round.details()
        }
        assertTrue(check(start).first.isEmpty())
        assertTrue(check(start + 4_999).first.isEmpty())
        val (ready, reasons) = check(start + 5_000)
        assertEquals("PE(2).zip", ready.single().name)
        assertFalse(ready.single().keepFiles)
        assertTrue(reasons.any { "stream.mp4" in it && "仍在变化" in it })
    }

    @Test fun `未写完的 ZIP 和末尾预分配的 7z 不走快速通道 完整副本和两卷 7z 可以`() {
        fun complete(vararg files: File): Boolean {
            val group = WatchPlanner.groups(files.map { WatchFile(it.name, it.name, it.length(), start) }).single()
            return WatchVolumes().complete(group) { temp.root.resolve(group.parts[it].name).inputStream() }
        }
        val zip = temp.newFile("PE(2).zip")
        ArchiveFixtures.writeZip(zip, mapOf("data.txt" to "ok".toByteArray()))
        assertTrue(complete(zip))
        zip.writeBytes(zip.readBytes().dropLast(8).toByteArray())
        assertFalse(complete(zip))
        val original = temp.newFile("source.7z")
        ArchiveFixtures.write7z(original, mapOf("file" to ByteArray(8192).also(java.util.Random(1)::nextBytes)))
        val bytes = original.readBytes()
        val first = temp.newFile("529.7z(1).001").apply { writeBytes(bytes.copyOfRange(0, 4096)) }
        val second = temp.newFile("529.7z(1).002").apply { writeBytes(ByteArray(bytes.size - 4096)) }
        assertFalse(complete(first, second))
        val parts = listOf(first, second)
        val group = WatchPlanner.groups(parts.map { WatchFile(it.name, it.name, it.length(), start) }).single()
        val probe = WatchVolumes()
        assertTrue(probe.needsMore(group) { parts[it].inputStream() })
        second.writeBytes(bytes.copyOfRange(4096, bytes.size))
        assertFalse(probe.needsMore(group) { parts[it].inputStream() })
        assertTrue(complete(second, first))
    }
}
