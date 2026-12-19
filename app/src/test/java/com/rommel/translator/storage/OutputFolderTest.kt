package com.rommel.translator.storage

import org.junit.Assert.*
import org.junit.Test

class OutputFolderTest {
    private class Documents : TreeDocuments {
        private val entries = linkedMapOf<String, FileEntry>()
        private val parents = mutableMapOf<String, String>()
        val requested = mutableListOf<String>()
        var createAs: ((String) -> String)? = null
        var snapshot: (FileEntry) -> FileEntry? = { it }

        fun add(
            id: String, name: String, parent: String = "root",
            directory: Boolean = false, size: Long = 0L
        ): String {
            val mime = if (directory) DIRECTORY_MIME else "application/octet-stream"
            entries[id] = FileEntry(id, name, mime, size, directory)
            parents[id] = parent
            return id
        }

        override fun createDocument(parent: String, name: String, mime: String): String {
            requested += name
            return createAs?.invoke(name) ?: add("new-${requested.size}", name, parent, mime == DIRECTORY_MIME)
        }

        override fun children(id: String) = entries.values.filter { parents[it.docId] == id }
        override fun entry(id: String) = entries[id]?.let(snapshot)
        override fun isChild(source: String, destination: String) =
            generateSequence(parents[destination]) { parents[it] }.take(entries.size).any { it == source }

        override fun input(id: String): Nothing = throw AssertionError("不应读取文件内容 $id")
        override fun output(id: String): Nothing = throw AssertionError("不应打开写入流 $id")
        override fun removeFile(id: String): Nothing = throw AssertionError("不应删除文档 $id")
    }

    @Test fun `文件在扩展名前编号 目录在完整名称后编号 连续创建继续避让`() {
        val docs = Documents()
        docs.add("a", "REPORT.TXT")
        docs.add("b", "report (1).txt")
        docs.add("c", "game.v2", directory = true)
        val folder = OutputFolder(docs, "root")
        val file = folder.create("report.txt")
        assertEquals("report (2).txt", file.name)
        assertFalse(file.isDir)
        assertEquals("report (3).txt", folder.create("report.txt").name)
        val directory = folder.create("game.v2", directory = true)
        assertTrue(directory.isDir)
        assertEquals("game.v2 (1)", directory.name)
        assertEquals("game.v2 (2)", folder.create("game.v2", directory = true).name)
    }

    @Test fun `已有文档和受保护的源文档即使改名并显示为空也不可复用`() {
        for (id in listOf("existing", "source")) {
            val docs = Documents()
            docs.add("existing", "old.txt")
            val folder = OutputFolder(docs, "root", protectedIds = setOf("source"))
            // 返回的 ID 与名称已经不再对应最初的列表，不能只比较名称。
            docs.createAs = { name -> docs.add(id, name) }
            assertThrows(IllegalStateException::class.java) { folder.create("new.txt") }
        }
    }

    @Test fun `提供方返回错误文件类型或非空目标时停止`() {
        for (directory in listOf(false, true)) {
            val docs = Documents()
            docs.createAs = { name -> docs.add("wrong", name, directory = !directory) }
            val folder = OutputFolder(docs, "root")
            assertThrows(IllegalStateException::class.java) { folder.create("item", directory) }
        }
        val docs = Documents()
        docs.createAs = { name -> docs.add("occupied", name, size = 12L) }
        assertThrows(IllegalStateException::class.java) { OutputFolder(docs, "root").create("item") }
    }

    @Test fun `文档在授权树内但属于下一层目录时不得当作直接子项`() {
        val docs = Documents()
        docs.add("sub", "sub", directory = true)
        docs.createAs = { name -> docs.add("nested", name, parent = "sub") }
        val folder = OutputFolder(docs, "root")
        assertThrows(IllegalStateException::class.java) { folder.create("item") }
        assertTrue(docs.isChild("root", "nested"))
        assertFalse(docs.isDirectChild("root", "nested"))
    }

    @Test fun `提供方补扩展名后按实际名称避让`() {
        val docs = Documents()
        val folder = OutputFolder(docs, "root")
        docs.createAs = { name -> docs.add("normalized", "$name.txt") }
        assertEquals("report.txt", folder.create("report").name)
        docs.createAs = null
        assertEquals("report (1).txt", folder.create("report.txt").name)
        assertEquals(listOf("report", "report (1).txt"), docs.requested)
    }

    @Test fun `新文档实际名称和旧项冲突时拒绝使用`() {
        val docs = Documents()
        docs.add("old", "report.txt")
        docs.createAs = { docs.add("new", "REPORT.TXT") }
        assertThrows(IllegalStateException::class.java) { OutputFolder(docs, "root").create("other.txt") }
    }

    @Test fun `同批第二次创建即使返回不同名称也不能使用首次的文档 ID`() {
        val docs = Documents()
        val folder = OutputFolder(docs, "root")
        val first = folder.create("first.txt")
        docs.createAs = { name -> docs.add(first.docId, name) }
        assertThrows(IllegalStateException::class.java) { folder.create("second.txt") }
    }

    @Test fun `新文档无法查询或查询 ID 与创建结果不同均停止`() {
        for (missing in listOf(true, false)) {
            val docs = Documents()
            docs.snapshot = { if (missing) null else it.copy(docId = "another") }
            assertThrows(IllegalStateException::class.java) { OutputFolder(docs, "root").create("item") }
        }
    }
}
