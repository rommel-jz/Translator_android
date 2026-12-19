package com.rommel.translator.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class PasteSessionTest {
    /** 模拟本地 SAF，路径被替换后仍可返回同一个文档 ID。 */
    private class Memory : PasteDocuments {
        data class Node(val parent: String, val entry: FileEntry, val text: String?)
        val nodes = linkedMapOf<String, Node>()
        val writes = mutableListOf<String>()
        val removals = mutableListOf<String>()
        var createAs: (FileEntry) -> String? = { null }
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

        override fun create(parent: String, name: String, source: FileEntry): String =
            createAs(source) ?: add(parent, "copy-$clock", name, if (source.isDir) null else "").docId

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
        docs.createAs = { if (it.docId == "first") "sibling" else null }
        docs.failure(folder)
        assertTrue(docs.writes.isEmpty())
        assertTrue(docs.removals.isEmpty())
        assertEquals("", docs.nodes.getValue("sibling").text)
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
}
