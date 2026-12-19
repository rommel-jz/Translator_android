package com.rommel.translator.ui

import com.rommel.translator.archive.ArchivePreview
import com.rommel.translator.archive.PreviewEntry
import org.junit.Assert.*
import org.junit.Test

class ArchiveContentsTest {
    private val apk = PreviewEntry("game/PLAY.APK", 10L, index = 209)

    @Test fun `提取 APK 只在全包唯一且允许选择时直接执行`() {
        val preview = ArchivePreview(listOf(apk), 215, 1000L, false, matchCount = 1, selectable = true)
        assertEquals(apk, preview.singleApkForExtraction())
        assertNull(preview.copy(matchCount = 2).singleApkForExtraction())
        assertNull(preview.copy(selectable = false).singleApkForExtraction())
        assertNull(preview.copy(entries = listOf(apk.copy(name = "PLAY.apk.txt"))).singleApkForExtraction())
    }

    @Test fun `跨页勾选允许同名不同序号 限制数量与累计路径长度`() {
        val many = (0 until 500).map { apk.copy(index = it) }
        assertNull(archiveSelectionProblem(many))
        assertNotNull(archiveSelectionProblem(many + apk.copy(index = 500)))
        val exact = listOf(apk.copy(name = "a".repeat(32768)), apk.copy(name = "b".repeat(32768), index = 999))
        assertNull(archiveSelectionProblem(exact))
        assertNotNull(archiveSelectionProblem(exact + apk.copy(index = 1000)))
        assertNotNull(archiveSelectionProblem(emptyList()))
        assertNotNull(archiveSelectionProblem(listOf(apk, apk)))
        assertNotNull(archiveSelectionProblem(listOf(apk.copy(size = -1))))
        assertNotNull(archiveSelectionProblem(listOf(apk, apk.copy(index = 0, size = Long.MAX_VALUE))))
    }
}
