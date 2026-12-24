package com.rommel.translator.watch

import kotlinx.coroutines.runBlocking
import com.rommel.translator.archive.ArchiveFixtures
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchBackgroundTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `夸克同一套卷副本号不同 结构通过后才可排队并再次核对`() {
        val source = temp.newFile("source.7z")
        ArchiveFixtures.write7z(source, mapOf("data" to ByteArray(8192).also(java.util.Random(11)::nextBytes)))
        val bytes = source.readBytes()
        val first = temp.newFile("528.7z(3).001").apply { writeBytes(bytes.take(4096).toByteArray()) }
        val last = temp.newFile("528.7z(4).002").apply { writeBytes(bytes.drop(4096).toByteArray()) }
        val files = listOf(last, first).map { WatchFile(it.name, it.name, it.length(), 12_345L) }
        val group = WatchPlanner.groups(files).single()
        assertEquals(listOf(first.name, last.name), group.parts.map { it.name })
        val probe = WatchVolumes()
        fun waiting() = probe.needsMore(group) { temp.root.resolve(group.parts[it].name).inputStream() }
        assertFalse(waiting())
        WatchPlanner.verifyQueued(group.name, files, 2, group.fingerprint, true) { key ->
            files.filter { WatchPlanner.matchesKey(it.name, key) }
        }
        last.writeBytes(ByteArray(last.length().toInt()))
        assertTrue(waiting())
        first.writeBytes(ByteArray(4096))
        assertTrue(waiting())
    }

    @Test fun `同名7z有多个副本时不混配 缺卷和临时文件继续等待`() {
        fun groups(vararg parts: String) = WatchPlanner.groups(parts.map { WatchFile(it, it, 100, 123L) })
        assertTrue(groups("x.7z(3).001", "x.7z(4).002", "x.7z(5).002").isEmpty())
        assertTrue(groups("x.7z(3).001", "x.7z(4).003").isEmpty())
        assertTrue(groups("x.7z(3).001", "x.7z(4).002.tmp").isEmpty())
        assertTrue(groups("x.7z(3).001", "y.7z(4).002").isEmpty())
        assertTrue(groups("x.zip(3).001", "x.zip(4).002").isEmpty())
        val exact = groups("x.7z(3).001", "x.7z(3).002", "x.7z(4).002")
        assertEquals("x.7z(3)", exact.single().name)
        assertEquals(2, exact.single().parts.size)
    }

    @Test fun `升级首次识别的错号分卷保留原件 新下载才能跟随自动清理`() {
        val ledger = WatchLedger(temp.root.resolve("ledger"))
        java.io.DataOutputStream(temp.root.resolve("ledger").outputStream()).use {
            it.writeInt(3)
            it.writeInt(0)
            it.writeInt(0)
            it.writeUTF("")
        }
        val groups = WatchPlanner.groups(listOf(
            WatchFile("1", "old.7z(3).001", 100, 2_000), WatchFile("2", "old.7z(4).002", 50, 3_000),
            WatchFile("3", "new.7z(1).001", 100, 2_000), WatchFile("4", "new.7z(2).002", 50, 3_000)
        ))
        ledger.observe(groups.filter { it.name.startsWith("old") }, 11_000)
        ledger.observe(groups, 13_000)
        val ready = WatchRound().candidates(WatchScan(groups, null), ledger, "", 19_000,
            busy = false, cleanupSince = 10_000, verified = { true })
        assertEquals(mapOf("old.7z(3)" to true, "new.7z(1)" to false), ready.associate { it.name to it.keepFiles })
    }

    @Test fun `全局清理开启后新目录直接跟随`() {
        val folder = WatchFolder("tree/Downloads", "Downloads")
        val config = WatchConfig(true, listOf(folder))
        assertTrue(config.allowCleanup(folder.token))
        assertFalse(config.needsCleanupConsent(WatchConfig()))
    }

    @Test fun `夸克持续写临时文件 完整包可补查 临时文件自身不入队`() = runBlocking {
        val ledger = WatchLedger(temp.root.resolve("ledger"))
        val catchUp = WatchCatchUp()
        suspend fun scan(time: Long) = WatchRound().candidates(
            WatchPlanner.scan("parent", true, emptySet()) { parent, _, directory ->
                if (parent == "parent") {
                    directory("child", "other")
                    listOf(WatchFile("ready", "PE(2).zip", 101, 10_000),
                        WatchFile("temp", "528.7z(1).001.quarkdownloading", time, time))
                } else listOf(WatchFile("old", "other.zip", 101, 10_000))
            }, ledger, "", time, busy = false, catchUp = catchUp, verified = { true }
        )
        assertTrue(scan(15_000).isEmpty())
        val ready = scan(21_000)
        assertEquals(listOf("PE(2).zip"), ready.map { it.name })
        assertTrue(ready.single().keepFiles)
    }

    @Test fun `同层出现新包也能唤起首次扫描时已经存在的近期包`() {
        val ledger = WatchLedger(temp.root.resolve("ledger"))
        val catchUp = WatchCatchUp()
        val zip = WatchFile("zip", "PE.zip", 100, 10_000)
        fun scan(time: Long, vararg files: WatchFile) = WatchRound().candidates(
            WatchScan(WatchPlanner.groups(files.toList(), "root"), null), ledger, "", time,
            busy = false, catchUp = catchUp, verified = { true })
        assertTrue(scan(15_000, zip).isEmpty())
        val ready = scan(21_000, zip, zip.copy(id = "new", name = "new.zip"))
        assertEquals(listOf("PE.zip"), ready.map { it.name })
        assertTrue(ready.single().keepFiles)
    }
}
