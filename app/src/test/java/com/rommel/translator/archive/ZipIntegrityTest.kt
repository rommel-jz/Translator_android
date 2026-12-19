package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipIntegrityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun stored(data: ByteArray) = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("ok/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("game/data.bin").apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
                time = 1600000000000L
            })
            zip.write(data)
        }
    }

    private fun inspect(file: File, progress: (String, Long, Long) -> Unit = { _, _, _ -> }) =
        file.inputStream().use { ZipIntegrity.check(it.channel, {}, progress) }

    @Test fun `只读检查逐块报告解码字节 不输出文件也不计目录`() {
        val file = temp.newFile("test.zip")
        val big = ByteArray(270_000) { it.toByte() }
        ArchiveFixtures.writeZip(file, linkedMapOf("目录/" to byteArrayOf(),
            "目录/图.png" to big, "empty" to byteArrayOf(), "readme" to byteArrayOf(3)))
        val original = file.readBytes()
        var last = 0L
        val names = mutableSetOf<String>()
        file.inputStream().use { input ->
            val result = ZipIntegrity.check(input.channel, {}) { name, done, total ->
                assertEquals(big.size + 1L, total)
                assertTrue(done in last..total)
                last = done
                names.add(name)
            }
            assertTrue(input.channel.isOpen)
            assertEquals(3, result.fileCount)
            assertEquals(big.size + 1L, result.bytes)
            assertEquals(result.bytes, last)
            assertTrue(names.containsAll(listOf("目录/图.png", "empty", "readme")))
        }
        assertArrayEquals(original, file.readBytes())
        assertEquals(listOf(file.name), temp.root.list()!!.toList())
    }

    @Test fun `损坏的 STORE 数据报告条目路径和 CRC`() {
        val file = stored(byteArrayOf(11, 12, 13))
        val central = requireNotNull(ArchiveExtractor.findZipLayout(file)).centralOffset.toInt()
        file.writeBytes(file.readBytes().apply { this[central - 1] = 14 })
        val message = assertThrows(ZipIntegrity.CheckFailed::class.java) { inspect(file) }.message.orEmpty()
        assertTrue(message, message.contains("game/data.bin"))
        assertTrue(message, message.contains("CRC"))
        assertEquals("诊断中只显示一次出错路径", message.indexOf("game/data.bin"), message.lastIndexOf("game/data.bin"))
    }

    @Test fun `只有目录或空文件时也可完成校验`() {
        for (name in listOf("empty/", "blank")) {
            val file = temp.newFile()
            ArchiveFixtures.writeZip(file, mapOf(name to byteArrayOf()))
            val result = inspect(file)
            assertEquals(if (name.endsWith('/')) 0 else 1, result.fileCount)
            assertEquals(0L, result.bytes)
        }
    }

    @Test fun `底层解码器异常也应包含文件或目录路径`() {
        for (name in listOf("bad.bin", "bad-dir/")) {
            val file = temp.newFile()
            ArchiveFixtures.writeZip(file, mapOf(name to if (name.endsWith('/')) byteArrayOf() else byteArrayOf(3)))
            file.writeBytes(file.readBytes().apply { this[30 + name.length] = 7 })
            val message = assertThrows(IOException::class.java) { inspect(file) }.message.orEmpty()
            assertTrue(message, message.contains(name.trimEnd('/')))
            assertTrue(message, message.contains("失败"))
        }
    }

    @Test fun `截断或无法支持的输入不能报告成功`() {
        val cut = stored(byteArrayOf(1))
        cut.writeBytes(cut.readBytes().dropLast(4).toByteArray())
        val failure = assertThrows(ZipIntegrity.CheckFailed::class.java) { inspect(cut) }.message.orEmpty()
        assertTrue(failure, failure.contains("不完整"))
        val other = temp.newFile().apply { writeText("not a zip") }
        val unsupported = temp.newFile()
        ArchiveFixtures.writeZip(unsupported, mapOf("../bad" to byteArrayOf(1)))
        for (file in listOf(other, unsupported)) {
            val error = assertThrows(IOException::class.java) { inspect(file) }
            assertFalse(error is ZipIntegrity.CheckFailed)
            val message = error.message.orEmpty()
            assertTrue(message, message.contains("不支持") && message.contains("ZIP"))
        }
    }

    @Test fun `取消在当前文件内生效并保留原异常`() {
        val file = stored(ByteArray(500_000))
        var read = 0L
        val cancel = CancellationException("stop")
        file.inputStream().use { input ->
            val thrown = assertThrows(CancellationException::class.java) {
                ZipIntegrity.check(input.channel, { if (read > 0L) throw cancel }) { _, done, _ -> read = done }
            }
            assertSame(cancel, thrown)
            assertTrue(read in 1L until 500_000L)
            assertTrue(input.channel.isOpen)
        }
    }

    @Test fun `检测期间同长度修改目录不能通过`() {
        val file = stored(byteArrayOf(1, 2, 3))
        val central = requireNotNull(ArchiveExtractor.findZipLayout(file)).centralOffset
        var changed = false
        val error = assertThrows(IOException::class.java) {
            inspect(file) { _, done, total ->
                if (done == total && !changed) {
                    RandomAccessFile(file, "rw").use { output ->
                        output.seek(central + 16)
                        output.write(1)
                    }
                    changed = true
                }
            }
        }
        assertTrue(changed)
        assertTrue(error.message.orEmpty().contains("变化"))
    }

    @Test fun `复核当前文档通道能区分同长度换包`() {
        val a = stored(byteArrayOf(1))
        val b = stored(byteArrayOf(2))
        assertEquals(a.length(), b.length())
        val result = inspect(a)
        assertTrue(a.inputStream().use { result.matches(it.channel) {} })
        assertFalse(b.inputStream().use { result.matches(it.channel) {} })
    }
}
