package com.rommel.translator.ui

import com.rommel.translator.storage.CopyPhase
import com.rommel.translator.storage.TreeDocuments
import com.rommel.translator.storage.DIRECTORY_MIME
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class PasteSessionTest {
    /** 模拟本地 SAF，路径被替换后仍可返回同一个文档 ID。 */
    private class Memory : TreeDocuments {
        data class Node(val parent: String, val entry: FileEntry, val text: String?)
        val nodes = linkedMapOf<String, Node>()
        val writes = mutableListOf<String>()
        val removals = mutableListOf<String>()
        var createAs: (String) -> String? = { null }
        var afterEntry: (FileEntry) -> Unit = {}
        var afterWrite: (String) -> Unit = {}
        private var clock = 0L

        init { add("", "dest") }

        fun add(parent: String, id: String, name: String = id, text: String? = null): FileEntry {
            val item = FileEntry(id, name, if (text == null) "vnd.android.document/directory" else "text/plain",
                text?.toByteArray()?.size?.toLong() ?: 0L, text == null, ++clock)
            nodes[id] = Node(parent, item, text)
            return item
        }

        fun replace(id: String, text: String) {
            val node = nodes.getValue(id)
            add(node.parent, id, node.entry.name, text)
        }

        override fun entry(id: String) = nodes[id]?.entry?.also(afterEntry)
        override fun children(id: String) = nodes.values.filter { it.parent == id }.map { it.entry }
        override fun isChild(source: String, destination: String) =
            generateSequence(destination) { nodes[it]?.parent }.take(nodes.size + 1).any { it == source }

        override fun createDocument(parent: String, name: String, mime: String): String =
            createAs(name) ?: add(parent, "copy-$clock", name, if (mime == DIRECTORY_MIME) null else "").docId

        override fun input(id: String): InputStream = checkNotNull(nodes.getValue(id).text).byteInputStream()

        override fun output(id: String): OutputStream {
            writes += id
            val opened = nodes.getValue(id)
            return object : ByteArrayOutputStream() {
                override fun close() {
                    if (nodes[id] !== opened) return
                    replace(id, toString("UTF-8"))
                    afterWrite(id)
                }
            }
        }

        override fun removeFile(id: String): Boolean {
            removals += id
            return nodes.remove(id) != null
        }

        fun failure(item: FileEntry): Exception = assertThrows(Exception::class.java) {
            runBlocking { PasteSession(this@Memory, "dest").paste(item) }
        }
    }

    @Test fun `子项失败或取消时保留副本目录和用户刚放入的文件`() {
        for (cause in listOf(IOException(), CancellationException("stop"))) {
            val docs = Memory()
            val folder = docs.add("", "folder")
            docs.add("folder", "child", text = "data")
            docs.afterWrite = { id ->
                docs.add(docs.nodes.getValue(id).parent, "keep", text = "mine")
                throw cause
            }
            val error = docs.failure(folder)
            if (cause is CancellationException) assertTrue(error is CancellationException)
            val copied = docs.children("dest").single()
            assertTrue(copied.isDir)
            assertTrue(docs.children(copied.docId).any { it.docId == "keep" })
            assertEquals("mine", docs.nodes.getValue("keep").text)
        }
    }

    @Test fun `同长度源文件被替换或源目录中途增加文件时不能报告成功`() {
        val file = Memory()
        val source = file.add("", "source", text = "old")
        file.afterWrite = { file.replace("source", "new") }
        file.failure(source)
        assertEquals("new", file.nodes.getValue("source").text)

        val tree = Memory()
        val folder = tree.add("", "folder")
        tree.add("folder", "child", text = "first")
        tree.afterWrite = { tree.add("folder", "late", text = "later") }
        tree.failure(folder)
        assertNotNull(tree.entry("late"))
    }

    @Test fun `创建返回源文件 父目录或旧目标时禁止写入和清理`() {
        for (id in listOf("source", "dest", "old")) {
            val docs = Memory()
            val source = docs.add("", "source", "report.txt", "data")
            docs.add("dest", "old", "report.txt", "mine")
            docs.createAs = { id }
            docs.failure(source)
            assertTrue(docs.writes.isEmpty())
            assertTrue(docs.removals.isEmpty())
        }
    }

    @Test fun `写入流关闭后目标短于已复制字节时失败`() {
        val docs = Memory()
        val source = docs.add("", "source", text = "data")
        docs.afterWrite = { docs.replace(it, "da") }
        docs.failure(source)
        assertEquals(1, docs.writes.size)
    }

    @Test fun `写完后目标被等长替换时不报告成功也不清理用户文件`() {
        val docs = Memory()
        val source = docs.add("", "source", text = "data")
        docs.afterWrite = { docs.replace(it, "mine") }
        docs.failure(source)
        assertEquals("mine", docs.nodes.getValue(docs.writes.single()).text)
        assertTrue(docs.removals.isEmpty())
    }

    @Test fun `第一次读取新文档后目标已被替换不能截断它`() {
        val docs = Memory()
        val source = docs.add("", "source", text = "data")
        docs.afterEntry = {
            if (docs.nodes.getValue(it.docId).parent == "dest" && it.size == 0L) {
                docs.replace(it.docId, "mine")
            }
        }
        docs.failure(source)
        assertTrue(docs.writes.isEmpty())
        assertTrue(docs.removals.isEmpty())
        assertEquals("mine", docs.nodes.getValue(docs.children("dest").single().docId).text)
    }

    @Test fun `创建子文件时返回源目录中另一空文件的 ID 不得覆盖`() {
        val docs = Memory()
        val folder = docs.add("", "folder")
        docs.add("folder", "first", text = "data")
        docs.add("folder", "sibling", text = "")
        docs.createAs = { if (it == "first") "sibling" else null }
        docs.failure(folder)
        assertTrue(docs.writes.isEmpty())
        assertTrue(docs.removals.isEmpty())
        assertEquals("", docs.nodes.getValue("sibling").text)
    }

    @Test fun `创建返回目标内部子目录的同名空文件时不得覆盖`() {
        val docs = Memory()
        val source = docs.add("", "source", "file.txt", "data")
        docs.add("dest", "subfolder")
        docs.add("subfolder", "nested", "file.txt", "")
        docs.createAs = { "nested" }
        docs.failure(source)
        assertTrue(docs.writes.isEmpty())
        assertTrue(docs.removals.isEmpty())
        assertEquals("", docs.nodes.getValue("nested").text)
    }

    @Test fun `创建返回同一授权树其他目录的同名空文件时保留它`() {
        val docs = Memory()
        val source = docs.add("", "source", "file.txt", "data")
        docs.add("", "other")
        docs.add("other", "old", "file.txt", "")
        docs.createAs = { "old" }
        docs.failure(source)
        assertTrue(docs.writes.isEmpty())
        assertTrue(docs.removals.isEmpty())
        assertEquals("", docs.nodes.getValue("old").text)
    }

    @Test fun `源目录把自身列为子目录时停止递归`() {
        val docs = Memory()
        val loop = docs.add("loop", "loop")
        docs.failure(loop)
        assertTrue(docs.children("dest").all { docs.children(it.docId).isEmpty() })
        assertNotNull(docs.entry("loop"))
        assertTrue(docs.removals.isEmpty())
    }

    @Test fun `同名文件继续编号并保留旧文件和空子目录`() = runBlocking {
        val docs = Memory()
        docs.add("dest", "old", "report.txt", "mine")
        docs.add("dest", "old1", "report (1).txt", "another")
        val file = docs.add("", "source", "report.txt", "data")
        val folder = docs.add("", "folder")
        docs.add("folder", "empty")
        val paste = PasteSession(docs, "dest")
        paste.paste(file)
        paste.paste(folder)
        val copies = docs.children("dest").associateBy { it.name }
        assertEquals("data", docs.nodes.getValue(copies.getValue("report (2).txt").docId).text)
        assertEquals("mine", docs.nodes.getValue("old").text)
        assertEquals("another", docs.nodes.getValue("old1").text)
        val empty = docs.children(copies.getValue("folder").docId).single()
        assertTrue(empty.isDir && empty.name == "empty" && docs.children(empty.docId).isEmpty())
    }

    @Test fun `取消时当前目标已被同长度用户文件替换 必须保留`() {
        val docs = Memory()
        val source = docs.add("", "source", text = "data")
        docs.afterWrite = {
            docs.replace(it, "mine")
            throw CancellationException("stop")
        }
        assertTrue(docs.failure(source) is CancellationException)
        val id = docs.writes.single()
        assertFalse(id in docs.removals)
        assertEquals("mine", docs.nodes.getValue(id).text)
    }

    @Test fun `单个目录内分别报告子文件复制和读回字节 复查源目录时显示已核对的文件数`() = runBlocking {
        val docs = Memory()
        val folder = docs.add("", "dir-id", "folder")
        val source = docs.add(folder.docId, "doc-id", "file.txt", "甲".repeat(50_000))
        docs.add(folder.docId, "empty", "empty.txt", "")
        val events = mutableListOf<CopyProgress>()
        PasteSession(docs, "dest") { events += it }.paste(folder)

        val path = "folder/file.txt"
        val updates = events.filter { it.path == path }
        assertTrue(events.any { it.phase == CopyPhase.PREPARE })
        for (phase in listOf(CopyPhase.WRITE, CopyPhase.VERIFY)) {
            val samples = updates.filter { it.phase == phase }
            assertTrue("缺少 $phase 分块进度", samples.any { it.bytes in 1L until source.size })
            assertTrue(samples.zipWithNext().all { (previous, next) -> previous.bytes <= next.bytes })
            assertEquals(source.size, samples.last().bytes)
            assertEquals(source.size, samples.last().total ?: -1L)
        }
        assertTrue(updates.indexOfLast { it.phase == CopyPhase.WRITE } <
            updates.indexOfFirst { it.phase == CopyPhase.VERIFY })
        assertTrue(events.any { it.phase == CopyPhase.RECHECK && it.completed == 2 })
        assertTrue(events.none { it.phase == CopyPhase.CLEANUP })
    }

    @Test fun `未知源大小时复制不报假总量 读回按实际写入的字节数核对`() = runBlocking {
        val docs = Memory()
        val file = docs.add("", "source", "file.txt", "中文和 bytes")
        val node = docs.nodes.getValue(file.docId)
        docs.nodes[file.docId] = node.copy(entry = file.copy(size = -1L))
        val events = mutableListOf<CopyProgress>()
        // 浏览器列表中未知大小显示为零，直接查文档时才会返回 -1。
        PasteSession(docs, "dest") { events += it }.paste(file.copy(size = 0L))
        val copied = events.last { it.phase == CopyPhase.WRITE }
        assertNull(copied.total)
        assertEquals(file.size, copied.bytes)
        val checked = events.last { it.phase == CopyPhase.VERIFY }
        assertEquals(file.size, checked.total ?: -1L)
        assertEquals(file.size, checked.bytes)
    }

    @Test fun `第二次核对目标时点停止 不得打开输出流或清理用户刚写入的文件`() {
        for (replaced in listOf(false, true)) {
            val docs = Memory()
            val source = docs.add("", "source", text = "data")
            var reads = 0
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    val operation = coroutineContext.job
                    docs.afterEntry = { entry ->
                        if (docs.nodes.getValue(entry.docId).parent == "dest" && ++reads == 2) {
                            if (replaced) docs.replace(entry.docId, "mine")
                            operation.cancel()
                        }
                    }
                    PasteSession(docs, "dest").paste(source)
                }
            }
            assertTrue(reads >= 2)
            assertTrue(docs.writes.isEmpty())
            if (replaced) {
                assertTrue(docs.removals.isEmpty())
                assertEquals("mine", docs.nodes.getValue(docs.children("dest").single().docId).text)
            }
        }
    }

    @Test fun `写入流关闭失败时报告清理 读回核对完整后只撤回本次副本`() {
        val docs = Memory()
        val source = docs.add("", "source", "file.txt", "data")
        docs.afterWrite = { throw IOException("写入失败") }
        val events = mutableListOf<CopyProgress>()
        assertThrows(IOException::class.java) {
            runBlocking { PasteSession(docs, "dest") { events += it }.paste(source) }
        }
        assertTrue(events.any { it.phase == CopyPhase.CLEANUP && it.path == source.name })
        assertEquals(listOf(docs.writes.single()), docs.removals)
        assertEquals("data", docs.nodes.getValue(source.docId).text)
    }

    @Test fun `读回过程中点停止时保留已写完的副本 不进入清理`() {
        val docs = Memory()
        val data = "a".repeat(150_000)
        val source = docs.add("", "source", "file.txt", data)
        val events = mutableListOf<CopyProgress>()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val operation = coroutineContext.job
                PasteSession(docs, "dest") { progress ->
                    events += progress
                    if (progress.phase == CopyPhase.VERIFY && progress.bytes > 0) operation.cancel()
                }.paste(source)
            }
        }
        assertTrue(events.none { it.phase == CopyPhase.CLEANUP })
        assertTrue(docs.removals.isEmpty())
        assertEquals(data, docs.nodes.getValue(docs.writes.single()).text)
    }
}
