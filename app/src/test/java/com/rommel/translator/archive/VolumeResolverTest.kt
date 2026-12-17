package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeResolverTest {

    @Test
    fun `part 分卷按数字顺序归为一组`() {
        val groups = VolumeResolver.groupNames(
            listOf("game.part2.rar", "game.part10.rar", "game.part1.rar")
        )
        assertEquals(1, groups.size)
        val g = groups[0]
        assertEquals("game.rar", g.displayName)
        assertEquals(ArchiveFormat.RAR, g.format)
        assertEquals(listOf("game.part1.rar", "game.part2.rar", "game.part10.rar"), g.names)
    }

    @Test
    fun `老式 rar 分卷主卷在前 r00 在后`() {
        val groups = VolumeResolver.groupNames(listOf("game.r01", "game.rar", "game.r00"))
        assertEquals(1, groups.size)
        assertEquals("game.rar", groups[0].displayName)
        assertEquals(listOf("game.rar", "game.r00", "game.r01"), groups[0].names)
    }

    @Test
    fun `z01 分卷 zip 是最后一卷`() {
        val groups = VolumeResolver.groupNames(listOf("game.zip", "game.z02", "game.z01"))
        assertEquals(1, groups.size)
        assertEquals("game.zip", groups[0].displayName)
        assertEquals(ArchiveFormat.ZIP, groups[0].format)
        assertEquals(listOf("game.z01", "game.z02", "game.zip"), groups[0].names)
    }

    @Test
    fun `数字编号分卷按数字顺序分组并显示基础名`() {
        val groups = VolumeResolver.groupNames(listOf("game.7z.002", "game.7z.010", "game.7z.001"))
        assertEquals(1, groups.size)
        val g = groups[0]
        assertEquals("game.7z", g.displayName)
        assertEquals(ArchiveFormat.SEVEN_Z, g.format)
        assertEquals(listOf("game.7z.001", "game.7z.002", "game.7z.010"), g.names)
    }

    @Test
    fun `不同压缩包分组互不干扰并按名称排序`() {
        val groups = VolumeResolver.groupNames(
            listOf("b.zip", "a.7z.002", "a.7z.001", "c.rar")
        )
        assertEquals(listOf("a.7z", "b.zip", "c.rar"), groups.map { it.displayName })
        assertEquals(listOf("a.7z.001", "a.7z.002"), groups[0].names)
    }

    @Test
    fun `格式识别与基础名`() {
        assertEquals(ArchiveFormat.ZIP, VolumeResolver.formatFromName("a.zip"))
        assertEquals(ArchiveFormat.SEVEN_Z, VolumeResolver.formatFromName("a.7z"))
        assertEquals(ArchiveFormat.RAR, VolumeResolver.formatFromName("a.RAR"))
        assertEquals(ArchiveFormat.TAR, VolumeResolver.formatFromName("a.tar"))
        assertEquals(ArchiveFormat.GZIP, VolumeResolver.formatFromName("a.tar.gz"))
        assertEquals(ArchiveFormat.BZIP2, VolumeResolver.formatFromName("a.tar.bz2"))
        assertEquals(ArchiveFormat.XZ, VolumeResolver.formatFromName("a.tar.xz"))
        assertEquals(ArchiveFormat.UNKNOWN, VolumeResolver.formatFromName("a.bin"))

        assertEquals("a", VolumeResolver.baseName("a.tar.gz"))
        assertEquals("a", VolumeResolver.baseName("a.7z"))
        // 视频后缀伪装包会去掉视频后缀
        assertEquals("a", VolumeResolver.baseName("a.mp4"))
    }

    @Test
    fun `压缩包与视频伪装包文件名判断`() {
        assertTrue(VolumeResolver.isArchiveName("a.zip"))
        assertTrue(VolumeResolver.isArchiveName("a.part1.rar"))
        assertTrue(VolumeResolver.isArchiveName("a.7z.001"))
        assertTrue(VolumeResolver.isArchiveName("movie.mp4"))
        assertTrue(VolumeResolver.isVideoLikeName("movie.MP4"))
        assertFalse(VolumeResolver.isVideoLikeName("a.zip"))
        assertFalse(VolumeResolver.isArchiveName("readme.txt"))
    }
}
