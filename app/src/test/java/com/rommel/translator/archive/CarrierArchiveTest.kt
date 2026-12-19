package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CarrierArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private fun detect(file: File) =
        file.inputStream().use { MediaArchiveDetector.detect(it.channel, file.name) }

    @Test
    fun `文档和无后缀候选按内容判断 不探测应用包或隐藏文件`() {
        for (name in listOf("样本.TXT", "文件.pdf", "package.bin", "download.dat", "无后缀", "movie.mp4")) {
            assertTrue(name, VolumeResolver.isProbeCandidate(name))
            val file = temp.newFile(name)
            file.writeText("普通文件的内容")
            assertNull(detect(file))
            ArchiveFixtures.writeZip(file, mapOf("hello" to "ok".toByteArray()))
            assertEquals(ArchiveFormat.ZIP, detect(file)?.format)
        }
        for (name in listOf("app.apk", "app.APK", "app.docx", ".nomedia", ".hidden.bin", "app.zip", "app.7z.001", "hosts")) {
            assertFalse(name, VolumeResolver.isProbeCandidate(name))
        }
        assertEquals("样本", VolumeResolver.baseName("样本.txt"))
        assertEquals("说明.txt", VolumeResolver.baseName("说明.txt.gz"))
    }

    @Test
    fun `单文件压缩流保留原有数据后缀并与输出目录分别命名`() {
        assertEquals("hidden", VolumeResolver.baseName("hidden.bin"))
        for (name in listOf("hidden.bin", "记录.txt", "实验.DAT", "文档.pdf")) {
            assertEquals(name, VolumeResolver.streamFileName(name))
        }
        assertEquals("hidden.bin", VolumeResolver.streamFileName("hidden.bin.xz"))
        assertEquals("hello", VolumeResolver.streamFileName("hello.gz"))
    }

    @Test
    fun `PDF 只识别文档结束之后拼接的包`() {
        val file = temp.newFile("manual.pdf")
        val files = mapOf("hello" to "ok".toByteArray())
        val prefix = "%PDF-1.7\nstream\n"
        ArchiveFixtures.writePrefixedZip(file, prefix.toByteArray(), files)
        file.appendText("\nendstream\n%%EOF\n")
        assertNull(detect(file))
        val complete = (prefix + "endstream\n%%EOF\n").toByteArray()
        ArchiveFixtures.writePrefixedZip(file, complete, files)
        assertEquals(complete.size.toLong(), detect(file)?.start)
        val prepared = ArchivePreparer.prepareStreams(
            listOf({ file.inputStream() }), listOf(file.length()), ArchiveFormat.UNKNOWN, file.name, temp.newFolder()
        ) {}
        assertEquals(file.length() - complete.size, prepared.file.length())
        assertEquals(ArchiveFormat.ZIP, prepared.format)
    }

    @Test
    fun `普通二进制文件仅仅读取小块 伪造的文件头不识别`() {
        val file = temp.newFile("sample.bin")
        for (head in listOf("BZhello world".toByteArray(), byteArrayOf(0x1f, 0x8b.toByte()), byteArrayOf(0x37, 0x7a, -68, -81, 0x27, 0x1c))) {
            file.writeBytes(head + ByteArray(32))
            assertNull(detect(file))
        }
        var total = 0
        val result = MediaArchiveDetector.detect(4L shl 30, file.name) { _, size ->
            total += size
            ByteArray(size)
        }
        assertNull(result)
        assertTrue(total.toString(), total < 140 * 1024)
    }
}
