package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeResolverTest {

    @Test
    fun `分卷 RAR 和 ZIP 缺首卷 中间卷或 ZIP 尾卷时指出文件名`() {
        fun missing(expected: String, vararg names: String) {
            val issue = VolumeResolver.groupNames(names.toList()).single().volumeIssue
            assertTrue("$names -> $issue", issue.orEmpty().contains(expected))
        }
        missing(".part02.rar", "AZ.part01.rar", "AZ.part03.rar")
        missing(".part1.rar", "AZ.part2.rar删")
        missing(".rar", "AZ.r00", "AZ.r01")
        missing(".r00", "AZ.rar", "AZ.r01")
        missing(".r01", "AZ.rar", "AZ.r00", "AZ.r02")
        missing(".z01", "AZ.z02", "AZ.zip")
        missing(".z02", "AZ.z01", "AZ.z03", "AZ.zip")
        missing(".zip", "AZ.z01", "AZ.z02")
    }

    @Test
    fun `普通压缩包和完整分卷允许解压`() {
        for (names in listOf(
            listOf("AZ.zip"), listOf("AZ.rar"), listOf("AZ.Z01删", "AZ.ZIP"),
            listOf("AZ.part01.rar", "AZ.part02.rar"), listOf("AZ.rar", "AZ.r00", "AZ.r01")
        )) assertNull(names.toString(), VolumeResolver.groupNames(names).single().volumeIssue)
    }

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
    fun `首卷末尾的删不影响识别且保留原始分卷名`() {
        val names = listOf("AZ.7z(1)(1).001删", "AZ.7z(1)(1).002", "AZ.7z(1)(1).003", "AZ.7z(1)(1).004")
        assertTrue(names.all(VolumeResolver::isArchiveName))
        val group = VolumeResolver.groupNames(names.reversed()).single()
        assertEquals(names, group.names)
        assertEquals("AZ.7z(1)(1)", group.displayName)
        assertNull(group.volumeIssue)
        assertEquals(ArchiveFormat.SEVEN_Z, group.format)
        assertEquals(ArchiveFormat.SEVEN_Z, VolumeResolver.formatFromName(names.first()))
        assertEquals("AZ(1)(1)", VolumeResolver.baseName(group.displayName))
    }

    @Test
    fun `同名下载副本各自分组且末卷也能带删除标记`() {
        val originals = listOf("AZ.7z.001", "AZ.7z.002")
        val copies = listOf("AZ.7z（2）.001", "AZ.7z（2）.002（删）")
        val groups = VolumeResolver.groupNames((originals + copies).reversed())
        assertEquals(listOf(originals, copies), groups.map { it.names })
        assertTrue(groups.all { it.format == ArchiveFormat.SEVEN_Z })
    }

    @Test
    fun `只忽略压缩包和分卷后明确的删除标记`() {
        assertEquals(ArchiveFormat.ZIP, VolumeResolver.formatFromName("待删.ZIP删"))
        assertEquals("待删", VolumeResolver.baseName("待删.ZIP删"))
        assertTrue(VolumeResolver.isArchiveName("a.7z.001删除"))
        assertTrue(VolumeResolver.isArchiveName("a.zip.002.删"))
        assertTrue(VolumeResolver.isArchiveName("a.rar【删】"))
        for (name in listOf("说明.txt删", "视频.mp4删", "a.7z.001下载中", "a.7z.001.tmp", "a.zip请勿删除")) {
            assertFalse(name, VolumeResolver.isArchiveName(name))
        }
    }

    @Test
    fun `正常卷和带删的同号卷同时存在时提示重复`() {
        val group = VolumeResolver.groupNames(listOf("AZ.7z.002", "AZ.7z.001删", "AZ.7z.001")).single()
        assertTrue(group.volumeIssue.orEmpty().contains("重复"))
        assertTrue(group.volumeIssue.orEmpty().contains(".001"))
        assertEquals(3, group.names.size)
    }

    @Test
    fun `提示最早缺少的数字卷且允许从零开始`() {
        fun issue(vararg names: String) = VolumeResolver.groupNames(names.toList()).single().volumeIssue
        assertTrue(issue("AZ.7z(1).002", "AZ.7z(1).003").orEmpty().contains("缺少分卷 .001"))
        assertTrue(issue("AZ.7z.001删", "AZ.7z.004").orEmpty().contains("缺少分卷 .002"))
        assertNull(issue("AZ.7z.000", "AZ.7z.001"))
        assertNull(issue("报告.2024"))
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
        // 媒体后缀伪装包会去掉媒体后缀
        assertEquals("a", VolumeResolver.baseName("a.mp4"))
        assertEquals("封面", VolumeResolver.baseName("封面.JPEG"))
        assertEquals("图", VolumeResolver.baseName("图.png"))
    }

    @Test
    fun `压缩包与视频伪装包文件名判断`() {
        assertTrue(VolumeResolver.isArchiveName("a.zip"))
        assertTrue(VolumeResolver.isArchiveName("a.part1.rar"))
        assertTrue(VolumeResolver.isArchiveName("a.7z.001"))
        assertFalse(VolumeResolver.isArchiveName("movie.mp4"))
        assertFalse(VolumeResolver.isArchiveName("photo.jpg"))
        for (name in listOf("movie.MP4", "cover.jpg", "a.PnG", "demo.JPEG", "demo.webp")) {
            assertTrue(VolumeResolver.isMediaName(name))
        }
        assertFalse(VolumeResolver.isMediaName("a.zip"))
        assertFalse(VolumeResolver.isArchiveName("readme.txt"))
    }
}
