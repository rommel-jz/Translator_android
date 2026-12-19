package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
}
