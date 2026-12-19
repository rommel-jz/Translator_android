package com.rommel.translator.ui

import com.rommel.translator.storage.CopyPhase
import com.rommel.translator.storage.TreeDocuments
import com.rommel.translator.storage.checkedWrite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class CheckedWriteTest {
    /** 同一路径始终返回相同 ID。已打开的流仍指向被替换前的文件。 */
    private class Memory : TreeDocuments {
        val target = FileEntry("out", "out.zip", "application/zip", 0, false, 1)
        val userFile = FileEntry("out/keep", "keep", "text/plain", 4, false)
        var current: FileEntry? = target
        var bytes = byteArrayOf()
        var opened = false
        var readFully = false
        var failRead = false
        var removals = 0
        var afterWrite: () -> Unit = {}
        var afterRead: () -> Unit = {}

        override fun entry(id: String) = current?.takeIf { it.docId == id }
        override fun children(id: String) = if (entry(id)?.isDir == true) listOf(userFile) else emptyList()
        override fun isChild(source: String, destination: String) = children(source).any { it.docId == destination }
        override fun createDocument(parent: String, name: String, mime: String): String = error("目标已创建")

        fun replace(data: ByteArray) {
            bytes = data
            current = target.copy(size = data.size.toLong(), modified = checkNotNull(current).modified + 1)
        }

        override fun output(id: String): OutputStream {
            opened = true
            val original = checkNotNull(entry(id))
            return object : ByteArrayOutputStream() {
                override fun close() {
                    if (current !== original) return
                    replace(toByteArray())
                    afterWrite()
                }
            }
        }

        override fun input(id: String): InputStream {
            if (failRead) throw IOException("无法回读")
            check(entry(id)?.isDir == false)
            return object : ByteArrayInputStream(bytes) {
                override fun close() {
                    readFully = available() == 0
                    afterRead()
                }
            }
        }

        override fun removeFile(id: String): Boolean {
            removals++
            if (entry(id) == null) return false
            current = null
            return true
        }

        fun expectFailure(cancel: Boolean = false, duringWrite: () -> Unit = {}) {
            val cause = assertThrows(Exception::class.java) {
                runBlocking {
                    checkedWrite(this@Memory, target) {
                        it.write("data".toByteArray())
                        duringWrite()
                        if (cancel) throw CancellationException("stop")
                    }
                }
            }
            assertEquals(cancel, cause is CancellationException)
        }
    }

    @Test fun `混合单字节和分段写入后回读所有内容并返回最终快照`() = runBlocking {
        val docs = Memory()
        val data = ByteArray(180_000) { it.toByte() }
        val saved = checkedWrite(docs, docs.target) {
            it.write(data[0].toInt())
            it.write(data, 1, data.size - 1)
        }
        assertTrue(docs.readFully)
        assertArrayEquals(data, docs.bytes)
        assertEquals(docs.current, saved)
        assertEquals(data.size.toLong(), saved.size)
        assertEquals(0, docs.removals)
    }

    @Test fun `回读开始后取消仍会登记已关闭的文件快照`() {
        val docs = Memory()
        val closed = mutableListOf<FileEntry>()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                checkedWrite(docs, docs.target, progress = { phase, _, _ ->
                    if (phase == CopyPhase.VERIFY) throw CancellationException("stop")
                }, onClosed = { closed += it }) { it.write("data".toByteArray()) }
            }
        }
        assertEquals(listOf(docs.current), closed)
        assertEquals(0, docs.removals)
    }

    @Test fun `关闭时换成目录或错误长度的文件不能登记监听排除`() {
        for (directory in listOf(true, false)) {
            val docs = Memory()
            docs.afterWrite = { docs.current = docs.target.copy(isDir = directory, size = if (directory) 4 else 5) }
            val closed = mutableListOf<FileEntry>()
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    checkedWrite(docs, docs.target, onClosed = { closed += it }) { it.write("data".toByteArray()) }
                }
            }
            assertTrue(closed.isEmpty())
            assertEquals(0, docs.removals)
        }
    }

    @Test fun `写前空文件只有时间戳变化也停止且不删除`() {
        val docs = Memory()
        docs.replace(byteArrayOf())
        docs.expectFailure()
        assertFalse(docs.opened)
        assertEquals(0, docs.removals)
    }

    @Test fun `写入期间原路径变成含用户文件的目录时取消不删除`() {
        val docs = Memory()
        docs.expectFailure(cancel = true) {
            docs.current = docs.target.copy(isDir = true, mime = "vnd.android.document/directory")
        }
        assertEquals(0, docs.removals)
        assertEquals(listOf(docs.userFile), docs.children(docs.target.docId))
    }

    @Test fun `取消时保留写入流尚未关闭就被换入的不同长度或等长文件`() {
        for (text in listOf("longer", "mine")) {
            val docs = Memory()
            docs.expectFailure(cancel = true) { docs.replace(text.toByteArray()) }
            assertEquals(0, docs.removals)
            assertEquals(text, docs.bytes.decodeToString())
        }
    }

    @Test fun `取消时提供方始终不报告修改时间则保留当前路径`() {
        val docs = Memory()
        docs.afterWrite = { docs.current = docs.current!!.copy(modified = 0L) }
        docs.afterRead = {
            docs.replace("mine".toByteArray())
            docs.current = docs.current!!.copy(modified = 0L)
        }
        docs.expectFailure(cancel = true)
        assertEquals(0, docs.removals)
        assertNotNull(docs.current)
    }

    @Test fun `取消时仍是自己的半成品则核对内容并撤回`() {
        val docs = Memory()
        docs.expectFailure(cancel = true)
        assertTrue(docs.readFully)
        assertEquals(1, docs.removals)
        assertNull(docs.current)
    }

    @Test fun `写入关闭时元数据正确但实际内容损坏或截断也不能成功`() {
        for (text in listOf("mine", "da")) {
            val docs = Memory()
            docs.afterWrite = { docs.bytes = text.toByteArray() }
            docs.expectFailure()
            assertEquals(0, docs.removals)
        }
    }

    @Test fun `核对流关闭时路径再次被替换则不能报告成功或撤回`() {
        for (cancel in listOf(false, true)) {
            val docs = Memory()
            docs.afterRead = { docs.replace("mine".toByteArray()) }
            docs.expectFailure(cancel)
            assertEquals(0, docs.removals)
            assertEquals("mine", docs.bytes.decodeToString())
        }
    }

    @Test fun `回读异常保留文件且不掩盖原取消`() {
        for (cancel in listOf(false, true)) {
            val docs = Memory()
            docs.failRead = true
            docs.expectFailure(cancel)
            assertEquals(0, docs.removals)
            assertEquals("data", docs.bytes.decodeToString())
        }
    }
}
