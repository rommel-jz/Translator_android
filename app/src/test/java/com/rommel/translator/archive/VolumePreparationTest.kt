package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VolumePreparationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `数字卷边读边合并 不积累临时分卷`() {
        val work = temp.newFolder()
        val chunks = List(7) { ByteArray(320_000) { it.toByte() } }
        val inputs = chunks.map { chunk ->
            {
                assertTrue("只允许一份合并缓存", work.listFiles()!!.size <= 1)
                chunk.inputStream()
            }
        }
        val prepared = ArchivePreparer.prepareStreams(
            inputs, chunks.map { it.size.toLong() }, ArchiveFormat.SEVEN_Z, "game.7z", work
        ) {}
        assertEquals(chunks.sumOf { it.size.toLong() }, prepared.file.length())
        assertTrue(prepared.volumeFiles.isEmpty())
    }

    @Test
    fun `实际读取字节数不符时停止并清理临时文件`() {
        val work = temp.newFolder()
        val result = runCatching {
            ArchivePreparer.prepareStreams(
                listOf({ "abc".byteInputStream() }, { "xyz".byteInputStream() }),
                listOf(4L, 2L), ArchiveFormat.ZIP, "game.zip", work
            ) {}
        }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("不完整"))
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test
    fun `ZIP 尾卷记录的总卷数与输入不符时停止`() {
        val src = temp.newFolder()
        ArchiveFixtures.writeSplitZip(File(src, "sample.zip"), mapOf("sample.bin" to ByteArray(250000)), 65536)
        val parts = listOf(File(src, "sample.z01"), File(src, "sample.zip"))
        val result = runCatching {
            ArchivePreparer.prepareStreams(
                parts.map { f -> { f.inputStream() } }, parts.map { it.length() }, ArchiveFormat.ZIP, "sample.zip", temp.newFolder()
            ) {}
        }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("分卷"))
    }
}
