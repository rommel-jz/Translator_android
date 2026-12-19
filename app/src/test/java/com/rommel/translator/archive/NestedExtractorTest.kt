package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class NestedExtractorTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(name: String, content: ByteArray): ByteArray {
        val source = temp.newFile()
        ArchiveFixtures.writeZip(source, mapOf(name to content))
        return source.readBytes()
    }

    @Test
    fun `逐层展开且不会碰原包 同名目录或 APK`() {
        val dir = temp.newFolder()
        val data = zip("inner.zip", zip("readme.txt", "ok".toByteArray()))
        File(dir, "sub").mkdir()
        val archive = File(dir, "sub/test.zip").apply { writeBytes(data) }
        val app = File(dir, "app.apk").apply { writeBytes(data) }
        val old = File(dir, "sub/test_extracted").apply { mkdir() }
        val result = NestedExtractor.extract(dir) {}
        assertEquals(2, result.extracted)
        assertEquals(0, result.skipped)
        assertArrayEquals(data, archive.readBytes())
        assertArrayEquals(data, app.readBytes())
        assertTrue(old.listFiles()!!.isEmpty())
        assertEquals("ok", File(dir, "sub/test_extracted (1)/inner_extracted/readme.txt").readText())
        assertTrue(File(dir, "sub/test_extracted (1)/inner.zip").isFile)
    }

    @Test
    fun `密码包 分卷 损坏的包及不安全条目只保留原内包`() {
        val dir = temp.newFolder()
        val bytes = zip("a.txt", "hi".toByteArray())
        File(dir, "data.zip.001删").writeBytes(bytes)
        File(dir, "data.zip.002").writeBytes(bytes)
        File(dir, "broken.zip").writeBytes(bytes.take(48).toByteArray())
        ArchiveFixtures.writeEncryptedZip(File(dir, "secret.zip"), "inside.txt", byteArrayOf(1), "pw")
        ArchiveFixtures.writeZip(File(dir, "unsafe.zip"), mapOf("ok" to bytes, "../bad" to bytes))
        val before = dir.list()!!.toSet()
        val result = NestedExtractor.extract(dir) {}
        assertEquals(0, result.extracted)
        assertEquals(4, result.skipped)
        assertEquals(before, dir.list()!!.toSet())
    }

    @Test
    fun `深度限制和空间不足时保留未展开的文件`() {
        val dir = temp.newFolder()
        File(dir, "a.zip").writeBytes(zip("b.zip", zip("c.zip", zip("text", byteArrayOf(1)))))
        assertEquals(NestedExtractor.Result(0, 1), NestedExtractor.extract(dir, 32L shl 20) {})
        assertEquals(1, dir.listFiles()!!.size)
        assertEquals(NestedExtractor.Result(2, 1), NestedExtractor.extract(dir) {})
        assertTrue(File(dir, "a_extracted/b_extracted/c.zip").isFile)
        assertFalse(File(dir, "a_extracted/b_extracted/c_extracted").exists())
    }

    @Test
    fun `单次最多展开十六个内包且多余原件仍可手动解压`() {
        val dir = temp.newFolder()
        val bytes = zip("one.txt", "hello".toByteArray())
        repeat(17) { File(dir, "item$it.zip").writeBytes(bytes) }
        assertEquals(NestedExtractor.Result(16, 1), NestedExtractor.extract(dir) {})
        assertEquals(17, dir.listFiles()!!.count { it.isFile })
        assertEquals(16, dir.listFiles()!!.count { it.isDirectory })
    }

    @Test
    fun `直接改名成 TXT 的内包可展开 普通文档保持原样`() {
        val dir = temp.newFolder()
        val disguised = File(dir, "item.txt")
        ArchiveFixtures.write7z(disguised, mapOf("game.apk" to "sample".toByteArray()), dictionarySize = 65536)
        val text = File(dir, "readme.txt").apply { writeText("普通的说明文件") }
        assertEquals(NestedExtractor.Result(1, 0), NestedExtractor.extract(dir) {})
        assertEquals("sample", File(dir, "item_extracted/game.apk").readText())
        assertTrue(disguised.isFile)
        assertEquals("普通的说明文件", text.readText())
    }

    @Test
    fun `取消只回收本次未完成的目录`() {
        val dir = temp.newFolder()
        File(dir, "a.zip").writeBytes(zip("text", ByteArray(128 * 1024)))
        assertThrows(CancellationException::class.java) {
            NestedExtractor.extract(dir) {
                if (File(dir, "a_extracted").exists()) throw CancellationException()
            }
        }
        assertEquals(listOf("a.zip"), dir.list()!!.toList())
    }
}
