package com.rommel.translator.ui

import com.rommel.translator.archive.VolumeResolver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZipIntegrityTargetTest {
    private val zip = FileEntry("tree/sub/game.zip", "game.ZIP", "application/zip", 123, false)

    @Test fun `首页按单个真实文件名判断 避免把孤立分卷的显示名称当成完整 ZIP`() {
        fun eligible(vararg names: String): Boolean {
            val group = VolumeResolver.groupNames(names.toList()).single()
            return canInspectZip(group.names.singleOrNull(), group.volumeIssue)
        }
        assertTrue(eligible("game.ZIP"))
        assertTrue(eligible("game.zip删"))
        assertFalse(eligible("game.zip.001"))
        assertFalse(eligible("game.zip.001删"))
        assertFalse(eligible("game.zip.001", "game.zip.002"))
        assertFalse(eligible("game.z01"))
        assertFalse(eligible("game.z01", "game.zip"))
        assertFalse(canInspectZip("game.zip", "缺少分卷"))
    }

    @Test fun `文件页当前子目录只给普通 ZIP 提供检测`() {
        val folder = zip.copy(docId = "folder", name = "game.z01", isDir = true)
        val unrelated = zip.copy(docId = "other", name = "other.z01")
        assertTrue(canInspectZip(zip, listOf(folder, zip, unrelated)))
        for (item in listOf(zip.copy(isDir = true), zip.copy(name = "game.zip.001"),
            zip.copy(name = "game.z01"), zip.copy(name = "other.7z"), zip.copy(name = "photo.png"))) {
            assertFalse(item.name, canInspectZip(item, listOf(item)))
        }
    }

    @Test fun `搜索只显示末卷时仍按完整目录排除分卷和同名副本`() {
        for (name in listOf("game.z01", "GAME.Z02删", "game.zip", "game.ZIP", "game.zip删")) {
            val other = zip.copy(docId = "other", name = name)
            val entries = listOf(other, zip)
            assertFalse(name, canInspectZip(zip, entries))
        }
        assertFalse(canInspectZip(zip, listOf(zip.copy(docId = "replacement"))))
    }
}
