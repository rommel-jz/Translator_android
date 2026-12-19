package com.rommel.translator.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class FileChecksumTest {
    private val item = FileEntry("doc", "sample.bin", "application/octet-stream", 3L, false, 10L)
    private val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private class Input(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false

        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 4096))

        override fun close() {
            closed = true
            super.close()
        }
    }

    private fun rejected(block: suspend () -> Unit) {
        val error = assertThrows(Exception::class.java) { runBlocking { block() } }
        assertFalse(error is CancellationException)
    }

    @Test fun `空文件和普通文件返回标准小写 SHA256`() = runBlocking {
        val empty = item.copy(size = 0L)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            fileSha256(empty, { empty }, { byteArrayOf().inputStream() }))
        assertEquals(abc, fileSha256(item, { item }, { "abc".byteInputStream() }))
    }

    @Test fun `短读多次时按实际字节累计进度并关闭输入流`() = runBlocking {
        val file = item.copy(size = 1_000_000L)
        val input = Input(ByteArray(1_000_000) { 'a'.code.toByte() })
        var last = 0L
        var intermediate = false
        val result = fileSha256(file, { file }, { input }) { done ->
            assertTrue(done in last..file.size)
            if (done in 1L until file.size) intermediate = true
            last = done
        }
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", result)
        assertTrue(intermediate)
        assertEquals(file.size, last)
        assertTrue(input.closed)
    }

    @Test fun `列表显示零但严格查询长度未知时读取到流结束`() = runBlocking {
        val unknown = item.copy(size = -1L)
        for (shown in listOf(item.copy(size = 0L), unknown)) {
            assertEquals(abc, fileSha256(shown, { unknown }, { "abc".byteInputStream() }))
        }
    }

    @Test fun `读取前文档丢失被替换或为目录时不打开流`() {
        for (current in listOf(null, item.copy(modified = 11L), item.copy(docId = "other"), item.copy(isDir = true))) {
            rejected { fileSha256(item, { current }, { fail("不应打开输入流"); null }) }
        }
        val folder = item.copy(isDir = true)
        rejected { fileSha256(folder, { folder }, { fail("不应读取目录"); null }) }
    }

    @Test fun `读完后文件被同长度内容替换或文档消失时不返回旧摘要`() {
        for (after in listOf(item.copy(modified = 11L), null)) {
            val input = Input("abc".toByteArray())
            rejected {
                fileSha256(item, { if (input.available() == 0) after else item }, { input })
            }
            assertTrue(input.closed)
            assertEquals(0, input.available())
        }
    }

    @Test fun `空流引用不当成空文件 已知长度与实际不符时拒绝`() {
        val empty = item.copy(size = 0L)
        rejected { fileSha256(empty, { empty }, { null }) }
        for (text in listOf("", "ab", "abcd")) {
            val input = Input(text.toByteArray())
            rejected { fileSha256(item, { item }, { input }) }
            assertTrue(input.closed)
        }
    }

    @Test fun `计算期间取消会关闭输入流并停止继续读取`() = runBlocking {
        val file = item.copy(size = 1_000_000L)
        val input = Input(ByteArray(file.size.toInt()))
        val calculation = async {
            fileSha256(file, { file }, { input }) { done -> if (done > 0L) cancel() }
        }
        assertTrue(runCatching { calculation.await() }.exceptionOrNull() is CancellationException)
        assertTrue(input.closed)
        assertTrue(input.available() in 1 until file.size.toInt())
    }

    @Test fun `纯摘要与 GitHub 前缀均规范成小写`() {
        for (value in listOf(abc, "  ${abc.uppercase()}  ", "sha256:$abc", "\tsha256:${abc.uppercase()}\n")) {
            assertEquals(abc, parseSha256(value))
        }
    }

    @Test fun `不能从截断 拼接或包含其他字符的输入截取摘要`() {
        for (value in listOf("", "sha256:", abc.dropLast(1), abc + "0", abc + abc,
            "sha256:" + abc.drop(1), "sha256:$abc\n$abc", "sha256:sha256:$abc",
            "g" + abc.drop(1), "Ａ" + abc.drop(1), abc.take(32) + " " + abc.drop(32),
            "sha1:$abc", "$abc  sample.bin")) {
            assertNull(value, parseSha256(value))
        }
    }
}
