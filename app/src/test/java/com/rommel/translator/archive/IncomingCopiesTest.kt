package com.rommel.translator.archive

import com.rommel.translator.storage.FileEntry
import com.rommel.translator.storage.WriteDocuments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class IncomingCopiesTest {
    private class Memory : WriteDocuments {
        val target = FileEntry("new", "copy.bin", "application/octet-stream", 0, false)
        var current = target
        var saved = byteArrayOf()
        var removed = false
        var open: () -> InputStream = { saved.inputStream() }

        override fun entry(id: String) = current
        override fun input(id: String) = open()
        override fun output(id: String): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                saved = toByteArray()
                current = target.copy(size = saved.size.toLong(), modified = 10)
            }
        }
        override fun removeFile(id: String): Boolean {
            removed = true
            return true
        }

        fun save(expected: Long? = null) = runBlocking {
            copyIncomingFile(this@Memory, target, "data".byteInputStream(), expected, ByteArray(2))
        }
    }

    @Test fun `未知源长度也分块写入并读回`() {
        val docs = Memory()
        var reads = 0
        docs.open = { reads++; docs.saved.inputStream() }
        assertTrue(docs.save())
        assertEquals("data", docs.saved.decodeToString())
        assertEquals(1, reads)
    }

    @Test fun `已知源长度与实际不符时停止并撤回本次写入`() {
        for (length in listOf(3L, 5L)) {
            val docs = Memory()
            assertThrows(IllegalStateException::class.java) { docs.save(length) }
            assertTrue(docs.removed)
        }
    }

    @Test fun `仅无法打开核对流时保留文件并报告未核对`() {
        for (error in listOf(IOException(), SecurityException())) {
            val docs = Memory()
            docs.open = { throw error }
            assertFalse(docs.save(4))
            assertFalse(docs.removed)
        }
    }

    @Test fun `打开失败时同路径文档已变化必须报错`() {
        val docs = Memory()
        docs.open = {
            docs.current = docs.current.copy(modified = 11)
            throw IOException()
        }
        assertThrows(IllegalStateException::class.java) { docs.save() }
        assertFalse(docs.removed)
    }

    @Test fun `等长内容不符或读取中途出错不能降级为仅写入`() {
        val docs = Memory()
        docs.open = { "mine".byteInputStream() }
        assertThrows(IllegalStateException::class.java) { docs.save() }
        assertFalse(docs.removed)

        val broken = Memory()
        broken.open = { object : InputStream() { override fun read(): Int = throw IOException() } }
        assertThrows(IOException::class.java) { broken.save() }
        assertFalse(broken.removed)
    }

    @Test fun `复制第一块后取消停止继续读源 核对时取消不删除成品`() {
        val docs = Memory()
        val source = "data".byteInputStream()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val task = coroutineContext.job
                val input = object : java.io.FilterInputStream(source) {
                    override fun read(b: ByteArray): Int = super.read(b).also { task.cancel() }
                }
                copyIncomingFile(docs, docs.target, input, 4, ByteArray(2))
            }
        }
        assertEquals(2, source.available())
        val other = Memory()
        other.open = { throw CancellationException("stop") }
        assertThrows(CancellationException::class.java) { other.save() }
        assertFalse(other.removed)
    }
}
