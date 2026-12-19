package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveIntegrityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun storedZip(): File = temp.newFile("sample.zip").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (name in listOf("a.txt", "b.txt")) {
                val data = "12345".toByteArray()
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                })
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    private fun extract(file: File, out: File = temp.newFolder()) =
        ArchiveExtractor.extract(file, ArchiveFormat.UNKNOWN, file.name, null, out) { _, _ -> }

    @Test
    fun `首个文件完整但后面的数据和中央目录丢失不能判定成功`() {
        val zip = storedZip()
        zip.writeBytes(zip.readBytes().copyOf(30 + "a.txt".length + 5))
        assertThrows(Exception::class.java) { extract(zip) }
    }

    @Test
    fun `同长度损坏不能由其他 ZIP 解码器跳过 CRC 校验`() {
        val zip = storedZip()
        val bytes = zip.readBytes()
        bytes[30 + "a.txt".length] = '6'.code.toByte()
        zip.writeBytes(bytes)
        assertThrows(Exception::class.java) { extract(zip) }
    }

    @Test
    fun `未使用数据描述符的 ZIP 本地头和目录校验值应匹配`() {
        val zip = storedZip()
        assertTrue(extract(zip))
        val bytes = zip.readBytes()
        bytes[14] = (bytes[14].toInt() xor 1).toByte()
        zip.writeBytes(bytes)
        assertThrows(Exception::class.java) { extract(zip) }
    }

    @Test
    fun `中央目录声明条目数少于实际目录时应报错`() {
        val zip = storedZip()
        val bytes = zip.readBytes()
        bytes[bytes.size - 22 + 8] = 1
        bytes[bytes.size - 22 + 10] = 1
        zip.writeBytes(bytes)
        assertThrows(Exception::class.java) { extract(zip) }
    }

    @Test
    fun `RAR4 缺少尾卷即使前几个文件已解出也不能成功`() {
        val parts = (1..2).map { index ->
            temp.newFile("part$index.tmp").also {
                ArchiveFixtures.copyResource("samples/rar/volumes/test-documents.part$index.rar", it)
            }
        }
        for (volumes in listOf(emptyList(), parts)) {
            assertThrows(Exception::class.java) {
                ArchiveExtractor.extract(parts.first(), ArchiveFormat.RAR, "archive.rar", null, temp.newFolder(), volumes) { _, _ -> }
            }
        }
    }

    @Test
    fun `TAR 缺少结束块时保留已解出的文件但不能清理源文件`() {
        val tar = temp.newFile("sample.tar")
        ArchiveFixtures.writeTar(tar, mapOf("a.txt" to byteArrayOf(1)))
        tar.writeBytes(tar.readBytes().copyOf(1024))
        val out = temp.newFolder()
        assertFalse(extract(tar, out))
        assertEquals(1L, File(out, "a.txt").length())
    }

    @Test
    fun `不安全路径被跳过时正常文件仍可用但不能自动清理`() {
        val zip = temp.newFile("unsafe.zip")
        ArchiveFixtures.writeZip(zip, mapOf("ok.txt" to byteArrayOf(1), "../skipped.txt" to byteArrayOf(2)))
        val out = temp.newFolder()
        assertFalse(extract(zip, out))
        assertTrue(File(out, "ok.txt").exists())
    }

    @Test
    fun `拼接 GZIP 的所有段均应保留并校验`() {
        val gzip = temp.newFile("message.txt.gz")
        for (text in listOf("first", "second")) {
            GZIPOutputStream(java.io.FileOutputStream(gzip, true)).use { it.write(text.toByteArray()) }
        }
        val out = temp.newFolder()
        assertTrue(extract(gzip, out))
        assertEquals("firstsecond", File(out, "message.txt").readText())
        gzip.writeBytes(gzip.readBytes().dropLast(2).toByteArray())
        assertThrows(Exception::class.java) { extract(gzip) }
    }

    @Test
    fun `单个大文件解压时会分块报告进度`() {
        val data = mapOf("app.apk" to ByteArray(512 * 1024))
        val zip = temp.newFile("app.zip")
        ArchiveFixtures.writeZip(zip, data)
        val seven = temp.newFile("app.7z")
        ArchiveFixtures.write7z(seven, data, dictionarySize = 64 * 1024)
        for (file in listOf(zip, seven)) {
            val progress = mutableListOf<Int>()
            val complete = ArchiveExtractor.extract(file, ArchiveFormat.UNKNOWN, file.name, null, temp.newFolder()) { p, _ ->
                progress += p
            }
            assertTrue(complete)
            assertTrue(progress.any { it in 1..99 })
            assertEquals(100, progress.last())
            assertEquals(progress.sorted(), progress)
        }
    }

    @Test
    fun `单文件 TAR 与 GZIP 在复制完成前持续更新进度`() {
        val data = ByteArray(512 * 1024).also { java.util.Random(77).nextBytes(it) }
        val tar = temp.newFile("big.tar")
        ArchiveFixtures.writeTar(tar, mapOf("big.bin" to data))
        val gz = temp.newFile("big.bin.gz")
        GZIPOutputStream(gz.outputStream()).use { it.write(data) }
        for (file in listOf(tar, gz)) {
            val out = temp.newFolder()
            val progress = mutableListOf<Int>()
            assertTrue(ArchiveExtractor.extract(file, ArchiveFormat.UNKNOWN, file.name, null, out) { p, _ -> progress.add(p) })
            assertTrue(progress.distinct().size > 2)
            assertEquals(progress.sorted(), progress)
            assertEquals(100, progress.last())
            assertTrue(data.contentEquals(File(out, "big.bin").readBytes()))
        }
    }

    @Test
    fun `RAR 切换分卷时进度不会回退`() {
        val parts = (1..3).map { i ->
            temp.newFile("vol$i.tmp").also { ArchiveFixtures.copyResource("samples/rar/volumes/stored.part$i.rar", it) }
        }
        val progress = mutableListOf<Int>()
        assertTrue(ArchiveExtractor.extract(parts.first(), ArchiveFormat.RAR, "data.rar", null, temp.newFolder(), parts) { p, _ ->
            progress.add(p)
        })
        assertTrue(progress.any { it in 1..99 })
        assertEquals(progress.sorted(), progress)
        assertEquals(100, progress.last())
    }
}
