package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test

class PreviewSpaceTest {
    private val gib = 1024L * 1024 * 1024
    private val zip = ArchivePreview(emptyList(), 230, 5 * gib, true, largestFile = 2 * gib)
    private val selected = listOf(PreviewEntry("game.apk", gib, index = 209))

    @Test fun `普通 ZIP 直写只计算目标容量 暂存才计入最大文件`() {
        val plan = StorageCheck.preview(zip, emptyList(), gib, shared = true, mayWriteDirectly = true)
        assertEquals(5 * gib, plan.output)
        assertEquals(7 * gib, plan.staged)
        assertTrue(plan.direct)
        assertFalse(plan.insufficient(5 * gib, null))
        assertTrue(plan.insufficient(5 * gib - 1, null))
    }

    @Test fun `跨页选择后只算选中项 但仍需缓存原包和写回副本`() {
        val plan = StorageCheck.preview(zip, selected, gib / 10, shared = true, mayWriteDirectly = true)
        assertEquals(1, plan.count)
        assertFalse(plan.direct)
        assertEquals(gib, plan.output)
        assertEquals(2 * gib, plan.staged)
        assertTrue(plan.insufficient(gib * 3 / 2, null))
        assertFalse(plan.insufficient(2 * gib, null))
        val largeCache = StorageCheck.preview(zip, selected, 3 * gib, true, false)
        assertEquals(4 * gib, largeCache.staged)
    }

    @Test fun `外置直写无需整包手机空间 选取时分开检查缓存与目标`() {
        val direct = StorageCheck.preview(zip, emptyList(), gib, false, true)
        assertFalse(direct.insufficient(gib / 10, 5 * gib))
        assertTrue(direct.insufficient(10 * gib, gib))
        assertFalse(direct.insufficient(0, null))
        val staged = StorageCheck.preview(zip, selected, gib / 2, false, true)
        assertEquals(gib * 3 / 2, staged.staged)
        assertFalse(staged.insufficient(staged.staged, gib))
        assertTrue(staged.insufficient(gib, gib))
        assertTrue(staged.insufficient(2 * gib, gib - 1))
    }

    @Test fun `未知大小不能显示为零 已知部分只作下界 选中大小独立于整包`() {
        val stream = ArchivePreview(emptyList(), 1, 0, false, hasUnknownSize = true)
        val unknown = StorageCheck.preview(stream, emptyList(), null, true, false)
        assertEquals("大小未知", unknown.outputLabel)
        assertEquals("大小未知", unknown.stagedLabel)
        assertFalse(unknown.insufficient(null, null))
        val mixed = StorageCheck.preview(zip.copy(hasUnknownSize = true), emptyList(), null, true, false)
        assertTrue(mixed.outputLabel.contains("至少"))
        assertTrue(mixed.stagedLabel.contains("至少"))
        val known = StorageCheck.preview(zip.copy(hasUnknownSize = true), selected, null, true, false)
        assertFalse(known.outputLabel.contains("至少"))
        assertTrue(known.stagedLabel.contains("至少"))
    }

    @Test fun `估算求和溢出不会变为负数或误当作空间充足`() {
        val plan = StorageCheck.preview(zip, emptyList(), Long.MAX_VALUE, false, false)
        assertEquals(Long.MAX_VALUE, plan.staged)
        assertTrue(plan.insufficient(100 * gib, null))
    }
}
