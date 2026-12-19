package com.rommel.translator.watch

import org.junit.Assert.*
import org.junit.Test

class ManualFingerprintTest {
    private val first = WatchFile("A", "data.7z.001", 100, 123)
    private val second = WatchFile("B", "data.7z.002", 32, 456)
    private val expected = WatchControl.manualFingerprint(listOf(first))

    @Test fun `相同 URI 下被替换或改名的文件不再自动处理`() {
        for (file in listOf(first.copy(size = 101), first.copy(size = 0), first.copy(modified = 124),
            first.copy(name = "new.zip"), first.copy(id = "other"))) {
            val error = assertThrows(IllegalStateException::class.java) {
                WatchControl.checkManual(expected, listOf(file))
            }
            assertTrue(error.message.orEmpty().contains("重新选择"))
        }
    }

    @Test fun `补卷重试先复核原卷 再将新增卷纳入校验`() {
        val files = listOf(second, first)
        val updated = WatchControl.refreshFingerprint(expected, listOf(first.id), files)
        assertNotEquals(expected, updated)
        WatchControl.checkManual(updated, files.reversed())
        assertThrows(IllegalStateException::class.java) {
            WatchControl.refreshFingerprint(expected, listOf(first.id), listOf(first.copy(modified = 999), second))
        }
        assertThrows(IllegalStateException::class.java) {
            WatchControl.checkManual(updated, listOf(first, second.copy(size = 5)))
        }
    }

    @Test fun `旧清单与无时间或大小的提供方可继续读取 缺少原始快照时不会补授清理许可`() {
        WatchControl.checkManual(null, listOf(first))
        WatchControl.checkManual(expected, emptyList())
        assertEquals("", WatchControl.manualFingerprint(listOf(first.copy(modified = 0))))
        assertEquals("", WatchControl.manualFingerprint(listOf(first.copy(size = 0))))
        assertEquals("", WatchControl.refreshFingerprint("", listOf(first.id), listOf(first, second)))
        assertNull(WatchControl.refreshFingerprint(null, listOf(first.id), listOf(first, second)))
    }
}
