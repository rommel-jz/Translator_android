package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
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

    private fun File.extract(out: File = temp.newFolder()) =
        ArchiveExtractor.extract(this, ArchiveFormat.ZIP, name, null, out) { _, _ -> }

    private fun fakeDirectory(): File = temp.newFile().also { file ->
        ArchiveFixtures.writeZip(file, mapOf("docs/" to byteArrayOf(1, 2, 3)))
        val cd = requireNotNull(ArchiveExtractor.findZipLayout(file)).centralOffset.toInt()
        file.writeBytes(file.readBytes().apply {
            // 目录记录声明空内容，但本地条目实际包含数据。
            fill(0, cd + 16, cd + 20)
            fill(0, cd + 24, cd + 28)
        })
    }

    @Test fun `直写不能将隐藏数据的条目当作空目录`() {
        val file = fakeDirectory()
        assertThrows(IOException::class.java) { file.inspect() }
    }

    @Test fun `暂存解压不能将隐藏数据的条目当作空目录`() {
        val file = fakeDirectory()
        assertThrows(IOException::class.java) { file.extract() }
    }

    @Test fun `带描述符时目录记录的压缩长度也必须与实际一致`() {
        val file = temp.newFile()
        ArchiveFixtures.writeZip(file, mapOf("a.bin" to byteArrayOf(1, 2, 3)))
        val cd = requireNotNull(ArchiveExtractor.findZipLayout(file)).centralOffset.toInt()
        file.writeBytes(file.readBytes().apply { this[cd + 20] = 1 })
        assertThrows(IOException::class.java) { file.extract() }
    }

    @Test fun `日文文件名末字节为反斜杠时仍为普通文件`() {
        val file = temp.newFile()
        val name = "日本語テスト表"
        val charset = Charset.forName("Shift_JIS")
        assertEquals(0x5c, name.toByteArray(charset).last().toInt())
        ZipOutputStream(file.outputStream(), charset).use { out ->
            out.putNextEntry(ZipEntry(name))
            out.write(42)
        }
        val entry = requireNotNull(file.inspect()).entries.single()
        assertFalse(entry.directory)
        assertEquals(name, entry.path)
        val preview = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null)
        assertEquals(name, preview.entries.single().name)
        val out = temp.newFolder()
        assertTrue(file.extract(out))
        assertArrayEquals(byteArrayOf(42), File(out, name).readBytes())
    }

    @Test fun `空目录可包含合法压缩流也可零字节存储`() {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("deflated/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("stored/").apply {
                method = ZipEntry.STORED
                size = 0
                crc = 0
            })
        }
        val entries = requireNotNull(file.inspect()).entries
        assertEquals(2, entries.count { it.directory })
        val out = temp.newFolder()
        assertTrue(file.extract(out))
        assertTrue(File(out, "deflated").isDirectory && File(out, "stored").isDirectory)
    }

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

    @Test fun `同一文档被等长同时间的另一包替换时必须核对新句柄`() {
        val original = stored(byteArrayOf(1, 2, 3))
        val replacement = stored(byteArrayOf(1, 2, 4))
        assertTrue(replacement.setLastModified(original.lastModified()))
        assertEquals(original.length(), replacement.length())
        assertEquals(original.lastModified(), replacement.lastModified())
        original.inputStream().use { held ->
            val zip = requireNotNull(DirectZip.open(held.channel) {})
            // 模拟相同 SAF URI 重新打开时指向另一个文件，旧句柄仍可读取。
            fun matches(current: File) = current.inputStream().use { zip.unchanged(it.channel) {} }
            assertTrue(matches(original))
            assertFalse(matches(replacement))
            assertTrue(held.channel.isOpen)
            val extended = original.copyTo(File(temp.root, "longer.zip"))
            extended.appendBytes(byteArrayOf(0))
            assertFalse(matches(extended))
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
