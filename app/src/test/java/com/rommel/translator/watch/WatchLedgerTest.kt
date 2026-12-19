package com.rommel.translator.watch

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchLedgerTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = temp.root.resolve("folder")
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)

    @Test fun `空基线和未初始化有区别 冷启动后仍能检测新包`() {
        val ledger = WatchLedger(file)
        assertFalse(ledger.initialized())
        assertNull(ledger.read())
        ledger.write(emptyMap())
        assertTrue(WatchLedger(file).initialized())
        assertEquals(emptyMap<String, WatchMark>(), WatchLedger(file).read())
    }

    @Test fun `重启后保留去重记录和等待中的下载`() {
        val marks = mapOf(first to WatchMark(90, true), second to WatchMark(100, false))
        WatchLedger(file).write(marks)
        assertEquals(marks, WatchLedger(file).read())
        WatchLedger(file).markHandled(listOf(second))
        assertTrue(WatchLedger(file).read()!!.values.all { it.handled })
    }

    @Test fun `无法完整读取清单时保守地重建基线`() {
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(WatchLedger(file).read())
        WatchLedger(file).write(mapOf(first to WatchMark(20, true)))
        assertTrue(WatchLedger(file).read()!!.getValue(first).handled)
    }

    @Test fun `手动处理不能提前建立基线或覆盖其他任务`() {
        val ledger = WatchLedger(file)
        ledger.markHandled(listOf(first))
        assertNull(ledger.read())
        ledger.write(mapOf(second to WatchMark(90, false)))
        ledger.markHandled(listOf(first))
        assertEquals(WatchMark(90, false), ledger.read()!![second])
        assertTrue(ledger.read()!!.getValue(first).handled)
    }

    @Test fun `一万条记录可以流式写入截断文件不会使已有记录被再次处理`() {
        val ledger = WatchLedger(file)
        val marks = (0..9999).associate { it.toString().padStart(64, '0') to WatchMark(it.toLong(), true) }
        ledger.write(marks)
        assertEquals(marks, ledger.read())
        java.io.RandomAccessFile(file, "rw").use { it.setLength(it.length() - 1) }
        assertNull(ledger.read())
    }

    @Test fun `下载临时文件暂时遮住旧包 重启后同一文件不再入队`() {
        val ledger = WatchLedger(file)
        val original = WatchFile("id", "a.zip", 100, 20)
        val groups = WatchPlanner.groups(listOf(original))
        val partial = WatchPlanner.groups(listOf(original, original.copy(id = "tmp", name = "a.zip.crdownload")))
        assertTrue(ledger.observe(groups, 0).values.single().handled)
        assertTrue(ledger.observe(partial, 5000).isEmpty())
        assertTrue(ledger.read()!!.isEmpty())
        val restored = WatchLedger(file).observe(groups, 60_000)
        assertTrue(restored.values.single().handled)
        assertEquals(restored, ledger.read())
        val changed = WatchPlanner.groups(listOf(original.copy(modified = 21)))
        assertEquals(WatchMark(70_000, false), ledger.observe(changed, 70_000).values.single())
    }

    @Test fun `手动处理不覆盖历史 等待中消失的包必须重新计时`() {
        val ledger = WatchLedger(file)
        ledger.write(mapOf(first to WatchMark(0, true), second to WatchMark(0, false)))
        assertTrue(ledger.observe(emptyList(), 1000).isEmpty())
        ledger.markHandled(listOf("c".repeat(64)))
        val sample = WatchPlanner.groups(listOf(WatchFile("id", "a.zip", 100, 20))).single()
        val groups = listOf(sample.copy(fingerprint = first), sample.copy(fingerprint = second))
        val restored = WatchLedger(file).observe(groups, 50_000)
        assertEquals(setOf(first, second), restored.keys)
        assertTrue(restored.getValue(first).handled)
        assertEquals(WatchMark(50_000, false), restored[second])
    }

    @Test fun `消失记录有上限 优先保留最近一批已处理文件`() {
        val ledger = WatchLedger(file)
        val oldest = WatchPlanner.groups(listOf(WatchFile("first", "first.zip", 1, 1)))
        val newer = WatchPlanner.groups(List(WatchLedger.MAX_HISTORY) { WatchFile("id$it", "$it.zip", 1, 1) })
        ledger.observe(oldest, 0)
        ledger.observe(newer, 100)
        ledger.markHandled(newer.map { it.fingerprint })
        ledger.observe(emptyList(), 200)
        val restored = WatchLedger(file).observe(oldest + newer, 300)
        assertFalse(restored.getValue(oldest.single().fingerprint).handled)
        assertTrue(newer.all { restored.getValue(it.fingerprint).handled })
    }
}
