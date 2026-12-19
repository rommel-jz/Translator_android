package com.rommel.translator.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class MediaArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private fun cover(ext: String) = temp.newFile("cover.$ext").also {
        ArchiveFixtures.copyResource("samples/media/cover.$ext", it)
    }

    private fun detect(file: File): ArchiveFormat? =
        file.inputStream().use { MediaArchiveDetector.detect(it.channel)?.format }

    private fun verifyArchive(file: File, expected: ArchiveFormat, entry: String, payload: ByteArray) {
        val original = file.readBytes()
        val format = detect(file)
        assertEquals(file.name, expected, format)
        val prepared = ArchivePreparer.prepareStreams(
            listOf({ file.inputStream() }), listOf(file.length()), requireNotNull(format), file.name, temp.newFolder()
        ) {}
        assertEquals(expected, prepared.format)
        val preview = ArchivePreviewer.list(prepared.file, prepared.format, file.name, null)
        assertTrue(preview.entries.any { it.name == entry })
        val dest = temp.newFolder()
        ArchiveExtractor.extract(prepared.file, prepared.format, file.name, null, dest, emptyList()) { _, _ -> }
        assertArrayEquals(payload, File(dest, entry).readBytes())
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun `正常的 JPEG PNG MP4 和不完整的压缩包签名均不显示解压`() {
        for (ext in listOf("jpg", "png", "mp4")) {
            val file = cover(ext)
            assertNull(detect(file))
            file.appendBytes(byteArrayOf(0x50, 0x4b, 3, 4, 0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c))
            file.appendBytes(ByteArray(48))
            assertNull(detect(file))
        }
    }

    @Test
    fun `真实视频后拼接 ZIP 可识别预览并原样解压`() {
        val file = cover("mp4")
        val data = "测试视频".toByteArray()
        ArchiveFixtures.writePrefixedZip(file, file.readBytes(), mapOf("data.txt" to data))
        verifyArchive(file, ArchiveFormat.ZIP, "data.txt", data)
    }

    @Test
    fun `JPEG 后拼接 ZIP64 并附加尾部数据仍可识别`() {
        val file = cover("jpg")
        val data = "图片测试".toByteArray()
        ArchiveFixtures.writeXzZip64Prefixed(file, file.readBytes(), "data.txt", data)
        file.appendBytes(ByteArray(70_000))
        verifyArchive(file, ArchiveFormat.ZIP, "data.txt", data)
    }

    @Test
    fun `尾部搜索分块且能识别跨缓冲区的 ZIP 目录记录`() {
        val file = cover("jpg")
        ArchiveFixtures.writePrefixedZip(file, file.readBytes() + ByteArray(100_000), mapOf("ok" to byteArrayOf(123)))
        file.appendBytes(ByteArray(65545))
        RandomAccessFile(file, "r").use { raf ->
            val match = MediaArchiveDetector.detect(file.length()) { offset, size ->
                assertTrue("单次请求过大 $size", size < 70_000)
                raf.seek(offset)
                ByteArray(size).also(raf::readFully)
            }
            assertEquals(ArchiveFormat.ZIP, match?.format)
        }
    }

    @Test
    fun `PNG 后拼接 7z 可识别预览并原样解压`() {
        val file = cover("png")
        val data = ByteArray(2400) { it.toByte() }
        val archive = temp.newFile("data.7z")
        ArchiveFixtures.write7z(archive, mapOf("data.bin" to data))
        file.appendBytes(archive.readBytes())
        verifyArchive(file, ArchiveFormat.SEVEN_Z, "data.bin", data)
    }

    @Test
    fun `图片和视频后拼接 RAR4 或 RAR5 都能识别`() {
        for ((ext, name) in listOf("jpg" to "rar4.rar", "mp4" to "rar5.rar")) {
            val file = cover(ext)
            val rar = temp.newFile(name)
            ArchiveFixtures.copyResource("samples/rar/$name", rar)
            file.appendBytes(rar.readBytes())
            assertEquals(ArchiveFormat.RAR, detect(file))
            val dest = temp.newFolder()
            ArchiveExtractor.extract(file, ArchiveFormat.UNKNOWN, file.name, null, dest, emptyList()) { _, _ -> }
            assertEquals(7L, File(dest, "FILE1.TXT").length())
        }
    }

    @Test
    fun `只有媒体扩展名而内容直接是压缩包也能识别`() {
        val payload = mapOf("a.txt" to "hi".toByteArray())
        val zip = temp.newFile("photo.jpg")
        ArchiveFixtures.writeZip(zip, payload)
        assertEquals(ArchiveFormat.ZIP, detect(zip))
        val seven = temp.newFile("clip.mp4")
        ArchiveFixtures.write7z(seven, payload)
        assertEquals(ArchiveFormat.SEVEN_Z, detect(seven))
    }

    @Test
    fun `大视频跳过 mdat 数据定位后接的 7z 不顺序读取整个视频`() {
        val video = cover("mp4")
        val archive = temp.newFile("sample.7z")
        // 小字典仅用于生成样本，避免测试进程的内存主要被压缩器占用。
        ArchiveFixtures.write7z(archive, mapOf("a.txt" to "test".toByteArray()), dictionarySize = 64 * 1024)
        RandomAccessFile(video, "rw").use { raf ->
            val start = raf.length()
            raf.seek(start)
            raf.writeInt(1)
            raf.writeBytes("mdat")
            val boxSize = 5L * 1024 * 1024 * 1024
            raf.writeLong(boxSize)
            raf.seek(start + boxSize)
            raf.write(archive.readBytes())
            var bytesRead = 0L
            val detected = MediaArchiveDetector.detect(raf.length()) { offset, size ->
                bytesRead += size
                check(bytesRead < 3 * 1024 * 1024) { "读取过多" }
                raf.seek(offset)
                ByteArray(size).also(raf::readFully)
            }
            assertEquals(ArchiveFormat.SEVEN_Z, detected?.format)
            assertEquals(start + boxSize, detected?.start)
        }
        val work = temp.newFolder()
        val result = ArchivePreparer.prepareStreams(
            listOf({ video.inputStream() }), listOf(video.length()), ArchiveFormat.UNKNOWN, video.name, work
        ) {}
        assertArrayEquals(archive.readBytes(), result.file.readBytes())
        assertEquals(archive.length(), work.listFiles()!!.sumOf { it.length() })
        val dest = temp.newFolder()
        ArchiveExtractor.extract(result.file, result.format, video.name, null, dest, emptyList()) { _, _ -> }
        assertEquals("test", File(dest, "a.txt").readText())
    }
}
