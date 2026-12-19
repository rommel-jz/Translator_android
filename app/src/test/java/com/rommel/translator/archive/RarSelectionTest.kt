package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32

class RarSelectionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sample(path: String) = temp.newFile().also {
        ArchiveFixtures.copyResource("samples/rar/$path", it)
    }

    private fun preview(file: File) =
        ArchivePreviewer.list(file, ArchiveFormat.RAR, "sample.rar", null, query = "2.txt")

    private fun extract(file: File, entries: List<PreviewEntry>, dest: File = temp.newFolder()) =
        ArchiveExtractor.extract(file, ArchiveFormat.RAR, "sample.rar", null, dest, selected = entries) { _, _ -> }

    @Test fun `普通 RAR4 和 RAR5 按全包序号只提取第二个文件`() {
        for (path in listOf("rar4.rar", "rar5.rar")) {
            val file = sample(path)
            val result = preview(file)
            assertTrue(result.selectable)
            assertEquals(1, result.entries.single().index)
            val out = temp.newFolder()
            assertTrue(extract(file, result.entries, out))
            assertEquals(listOf("FILE2.TXT"), out.list()!!.toList())
            assertEquals("file2", File(out, "FILE2.TXT").readText().trim())
        }
    }

    @Test fun `即使只传首卷也拒绝对分卷 RAR 按条目提取`() {
        for (path in listOf("volumes/test-documents.part1.rar", "volumes/stored.part1.rar")) {
            val file = sample(path)
            val result = ArchivePreviewer.list(file, ArchiveFormat.RAR, "sample.rar", null)
            assertFalse(result.selectable)
            assertThrows(IllegalStateException::class.java) { extract(file, result.entries.take(1)) }
        }
    }

    private fun fixHeader(data: ByteArray, start: Int) {
        val length = data[start + 5].toInt()
        val crc = CRC32().apply { update(data, start + 2, length - 2) }.value
        data[start] = crc.toByte()
        data[start + 1] = (crc shr 8).toByte()
    }

    @Test fun `RAR4 选择保留子目录且拒绝固实标记`() {
        val file = sample("rar4.rar")
        val data = file.readBytes()
        // 样本第二个文件头位于 68，替换等长路径并重算头校验。
        "dir\\a.txt".toByteArray().copyInto(data, 100)
        fixHeader(data, 68)
        file.writeBytes(data)
        val entries = ArchivePreviewer.list(file, ArchiveFormat.RAR, "sample.rar", null).entries.takeLast(1)
        val out = temp.newFolder()
        assertTrue(extract(file, entries, out))
        assertTrue(File(out, "dir/a.txt").isFile)
        data[10] = 8
        fixHeader(data, 7)
        file.writeBytes(data)
        assertFalse(preview(file).selectable)
        assertThrows(IllegalStateException::class.java) { extract(file, entries) }
    }

    @Test fun `RAR4 条目过期或数据校验失败时不能报告成功`() {
        val file = sample("rar4.rar")
        val entry = preview(file).entries.single()
        assertThrows(IllegalStateException::class.java) { extract(file, listOf(entry.copy(name = "other.txt"))) }
        file.writeBytes(file.readBytes().apply { this[109] = 0 })
        assertThrows(Exception::class.java) { extract(file, listOf(entry)) }
    }
}
