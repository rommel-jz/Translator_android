package com.rommel.translator.archive

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ZipNameEncodingTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun makeZip(name: String, encoding: String, entryName: String): File {
        val file = folder.newFile(name)
        ZipArchiveOutputStream(file).use { zos ->
            zos.setEncoding(encoding)
            zos.putArchiveEntry(ZipArchiveEntry(entryName))
            zos.write("hello".toByteArray(Charsets.UTF_8))
            zos.closeArchiveEntry()
        }
        return file
    }

    @Test
    fun `GBK 文件名压缩包能被识别并正确解压出中文文件名`() {
        val zip = makeZip("gbk.zip", "GBK", "中文测试.txt")
        val charset = ZipNameEncoding.detect(zip)
        assertEquals("GBK", charset?.name())

        val out = folder.newFolder("gbk_out")
        ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, "gbk.zip", null, out) { _, _ -> }
        assertTrue(File(out, "中文测试.txt").exists())
    }

    @Test
    fun `Shift_JIS 文件名压缩包能被识别`() {
        val zip = makeZip("sjis.zip", "Shift_JIS", "日本語テスト.txt")
        val charset = ZipNameEncoding.detect(zip)
        assertEquals("Shift_JIS", charset?.name())

        val out = folder.newFolder("sjis_out")
        ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, "sjis.zip", null, out) { _, _ -> }
        assertTrue(File(out, "日本語テスト.txt").exists())
    }

    @Test
    fun `UTF-8 文件名压缩包不需要转码`() {
        val zip = makeZip("utf8.zip", "UTF-8", "中文测试.txt")
        assertNull(ZipNameEncoding.detect(zip))
    }

    @Test
    fun `压缩包内容不受文件名编码影响`() {
        val zip = makeZip("gbk2.zip", "GBK", "数据/说明.txt")
        val out = folder.newFolder("gbk2_out")
        ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, "gbk2.zip", null, out) { _, _ -> }
        val extracted = File(out, "数据/说明.txt")
        assertTrue(extracted.exists())
        assertEquals("hello", extracted.readText())
    }
}
