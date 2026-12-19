package com.rommel.translator.archive

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32

class SelectionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `搜索覆盖第二百项之后且保留目录序号和整包统计`() {
        val zip = temp.newFile("many.zip")
        val data = (0..205).associate { "dir/data$it" to byteArrayOf(1) } +
            mapOf("game/Play.APK" to byteArrayOf(2,3), "play.apk.log" to byteArrayOf(4))
        ArchiveFixtures.writeZip(zip, data)
        val results = ArchivePreviewer.list(zip, ArchiveFormat.ZIP, zip.name, null,
            limit = 1, query = "play", offset = 1)
        assertEquals(208, results.totalCount)
        assertEquals(209L, results.totalSize)
        assertEquals(2, results.matchCount)
        assertEquals("play.apk.log", results.entries.single().name)
        val apk = zip.inputStream().use { ArchivePreviewer.listSeekable(it, zip.length(), zip.name,
            null, apkOnly = true) }!!
        assertEquals(1, apk.matchCount)
        assertEquals(206, apk.entries.single().index)
        assertEquals(CRC32().apply { update(byteArrayOf(2, 3)) }.value, apk.entries.single().zipCrc32)
        assertTrue(apk.selectable)
    }

    @Test fun `勾选只提取目标并保留子目录 同名文件不混淆`() {
        val data = mapOf("a/app.apk" to "large".toByteArray(), "b/app.apk" to "test".toByteArray())
        for (format in listOf(ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.TAR)) {
            val file = temp.newFile("test.${format.label}")
            when (format) {
                ArchiveFormat.ZIP -> ArchiveFixtures.writeZip(file, data)
                ArchiveFormat.SEVEN_Z -> ArchiveFixtures.write7z(file, data)
                else -> ArchiveFixtures.writeTar(file, data)
            }
            val result = ArchivePreviewer.list(file, format, file.name, null, query = "b/")
            assertTrue(result.selectable)
            val out = temp.newFolder()
            assertTrue(ArchiveExtractor.extract(file, format, file.name, null, out,
                selected = result.entries) { _, _ -> })
            assertFalse(File(out, "a").exists())
            assertEquals("test", File(out, "b/app.apk").readText())
        }
    }

    @Test fun `预览后被替换的条目不能静默提取或退回全包`() {
        val zip = temp.newFile()
        ArchiveFixtures.writeZip(zip, mapOf("new" to byteArrayOf(7)))
        for (entry in listOf(PreviewEntry("old", 1, index = 0), PreviewEntry("new", 2, index = 0),
            PreviewEntry("new", 1, index = 4))) {
            val out = temp.newFolder()
            assertThrows(IllegalStateException::class.java) {
                ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, zip.name, null, out,
                    selected = listOf(entry)) { _, _ -> }
            }
            assertTrue(out.listFiles()!!.isEmpty())
        }
    }

    @Test fun `包内搜索选中的同名等长 APK 换内容后拒绝提取`() {
        val zip = temp.newFile("game.zip")
        fun write(value: Byte) = ArchiveFixtures.writeZip(zip, linkedMapOf(
            "README" to byteArrayOf(0),
            "game/run.apk" to byteArrayOf(1, 2, value)
        ))
        write(3)
        val selected = ArchivePreviewer.list(zip, ArchiveFormat.ZIP, zip.name, null,
            query = "RUN", apkOnly = true).entries
        assertEquals(1, selected.single().index)
        write(4)
        val refreshed = ArchivePreviewer.list(zip, ArchiveFormat.ZIP, zip.name, null,
            limit = 1, offset = 1).entries
        assertNotEquals(selected, refreshed)
        val out = temp.newFolder()
        assertThrows(IllegalStateException::class.java) {
            ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, zip.name, null, out,
                selected = selected) { _, _ -> }
        }
        assertTrue(out.listFiles()!!.isEmpty())
    }

    @Test fun `无校验值的旧任务仍可提取且空文件的零校验值不会被丢弃`() {
        val zip = temp.newFile("empty.zip")
        ArchiveFixtures.writeZip(zip, mapOf("empty" to byteArrayOf()))
        val item = ArchivePreviewer.list(zip, ArchiveFormat.ZIP, zip.name, null).entries.single()
        assertEquals(0L, item.zipCrc32)
        val out = temp.newFolder()
        assertTrue(ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, zip.name, null, out,
            selected = listOf(item.copy(zipCrc32 = null))) { _, _ -> })
        assertTrue(File(out, "empty").isFile)
    }

    @Test fun `TAR 符号链接不进入 APK 搜索且后续序号不变`() = checkTarLink(TarConstants.LF_SYMLINK)

    @Test fun `TAR 硬链接不进入 APK 搜索且后续序号不变`() = checkTarLink(TarConstants.LF_LINK)

    private fun checkTarLink(kind: Byte) {
        val tar = temp.newFile("game.tar")
        TarArchiveOutputStream(tar.outputStream()).use { out ->
            out.putArchiveEntry(TarArchiveEntry("first.bin").apply { size = 1 })
            out.write(1)
            out.closeArchiveEntry()
            out.putArchiveEntry(TarArchiveEntry("alias.apk", kind).apply { linkName = "first.bin" })
            out.closeArchiveEntry()
            out.putArchiveEntry(TarArchiveEntry("real.apk").apply { size = 1 })
            out.write(2)
            out.closeArchiveEntry()
        }
        val files = ArchivePreviewer.list(tar, ArchiveFormat.TAR, tar.name, null)
        assertEquals(listOf("first.bin", "real.apk"), files.entries.map { it.name })
        assertEquals(2, files.totalCount)
        val apks = ArchivePreviewer.list(tar, ArchiveFormat.TAR, tar.name, null, apkOnly = true)
        assertEquals(1, apks.matchCount)
        assertEquals(2, apks.entries.single().index)
        val out = temp.newFolder()
        assertTrue(ArchiveExtractor.extract(tar, ArchiveFormat.TAR, tar.name, null, out,
            selected = apks.entries) { _, _ -> })
        assertArrayEquals(byteArrayOf(2), File(out, "real.apk").readBytes())
        assertEquals(listOf("real.apk"), out.list()!!.toList())
        val old = temp.newFolder()
        assertThrows(IllegalStateException::class.java) {
            ArchiveExtractor.extract(tar, ArchiveFormat.TAR, tar.name, null, old,
                selected = listOf(PreviewEntry("alias.apk", 0, index = 1))) { _, _ -> }
        }
        assertTrue(old.listFiles()!!.isEmpty())
    }
}
