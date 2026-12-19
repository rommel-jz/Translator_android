package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DirectZipTest {
    @get:Rule val temp = TemporaryFolder()

    private fun stored(data: ByteArray): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("data").apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
                time = 1600000000000L
            })
            zip.write(data)
        }
    }

    private fun File.inspect() = inputStream().use { DirectZip.open(it.channel) {} }

    @Test fun `按序号读任意条目且不关闭外部流`() {
        val file = temp.newFile()
        val large = ByteArray(202_400) { it.toByte() }
        ArchiveFixtures.writeZip(file, linkedMapOf(
            "空目录/" to byteArrayOf(), "a\\b" to large, "c" to byteArrayOf(1), "empty" to byteArrayOf()
        ))
        file.inputStream().use { input ->
            val zip = requireNotNull(DirectZip.open(input.channel) {})
            assertEquals(listOf("空目录", "a/b", "c", "empty"), zip.entries.map { it.path })
            assertTrue(zip.entries.first().directory)
            assertEquals(large.size + 1L, zip.totalSize)
            for (index in listOf(2, 1, 3)) {
                val output = object : ByteArrayOutputStream() {
                    override fun close() = error("不应关闭调用方的输出流")
                }
                var last = 0L
                zip.write(zip.entries[index], output) { count ->
                    assertTrue(count >= last)
                    last = count
                }
                assertArrayEquals(listOf(large, byteArrayOf(1), byteArrayOf())[index - 1], output.toByteArray())
                assertEquals(zip.entries[index].size, last)
                assertTrue(input.channel.isOpen)
            }
        }
    }

    @Test fun `存储模式可读且同长度换包时指纹不同`() {
        val a = stored(byteArrayOf(1, 2, 3))
        val b = stored(byteArrayOf(1, 2, 4))
        assertEquals(a.length(), b.length())
        a.inputStream().use { input ->
            val zip = requireNotNull(DirectZip.open(input.channel) {})
            val output = ByteArrayOutputStream()
            zip.write(zip.entries.single(), output) {}
            assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
            assertEquals(zip.fingerprint, a.inspect()!!.fingerprint)
            assertNotEquals(zip.fingerprint, b.inspect()!!.fingerprint)
        }
    }

    @Test fun `冲突和越界路径在打开时排除`() {
        for (paths in listOf(
            listOf("a", "a/b"), listOf("a/b", "a"), listOf("a/b", "A/b"),
            listOf("a/b", "a\\b"), listOf("../outside"), listOf("dir/../bad"),
            listOf("/outside"), listOf("D:\\file"), listOf("a//b"),
            listOf("bad?name"), listOf("a/".repeat(64) + "b"), listOf("字".repeat(86))
        )) {
            val file = temp.newFile()
            ArchiveFixtures.writeZip(file, paths.associateWith { byteArrayOf(1) })
            assertNull(paths.toString(), file.inspect())
        }
    }

    @Test fun `非普通 ZIP 交给原流程`() {
        val prefixed = temp.newFile()
        ArchiveFixtures.writePrefixedZip(prefixed, byteArrayOf(1), mapOf("a" to byteArrayOf(1)))
        assertNull(prefixed.inspect())
        val locked = File(temp.root, "locked.zip")
        ArchiveFixtures.writeEncryptedZip(locked, "a", byteArrayOf(1), "example")
        assertNull(locked.inspect())
        val truncated = stored(byteArrayOf(1))
        truncated.writeBytes(truncated.readBytes().dropLast(1).toByteArray())
        assertNull(truncated.inspect())
    }

    @Test fun `篡改本地头或内容不能通过校验`() {
        for (offset in listOf(14, 30, 34)) {
            val file = stored(byteArrayOf(1, 2, 3))
            file.writeBytes(file.readBytes().apply { this[offset] = (this[offset].toInt() xor 1).toByte() })
            file.inputStream().use { input ->
                val zip = requireNotNull(DirectZip.open(input.channel) {})
                assertThrows(IOException::class.java) {
                    zip.write(zip.entries.single(), ByteArrayOutputStream()) {}
                }
            }
        }
    }

    @Test fun `带数据描述符的条目不能写出超过目录声明长度的数据`() {
        val file = temp.newFile()
        ArchiveFixtures.writeZip(file, mapOf("small" to byteArrayOf(1, 2, 3)))
        val directory = requireNotNull(ArchiveExtractor.findZipLayout(file)).centralOffset.toInt()
        file.writeBytes(file.readBytes().apply { this[directory + 24] = 1 })
        file.inputStream().use { input ->
            val zip = requireNotNull(DirectZip.open(input.channel) {})
            val output = ByteArrayOutputStream()
            assertThrows(IOException::class.java) { zip.write(zip.entries.single(), output) {} }
            assertTrue(output.size() <= 1)
        }
    }

    @Test fun `取消扫描和取消解码立即传播`() {
        val file = stored(ByteArray(180_000))
        file.inputStream().use { input ->
            assertThrows(CancellationException::class.java) {
                DirectZip.open(input.channel) { throw CancellationException() }
            }
            val zip = requireNotNull(DirectZip.open(input.channel) {})
            val output = ByteArrayOutputStream()
            assertThrows(CancellationException::class.java) {
                zip.write(zip.entries.single(), output) { throw CancellationException() }
            }
            assertTrue(output.size() < 180_000)
        }
    }
}
