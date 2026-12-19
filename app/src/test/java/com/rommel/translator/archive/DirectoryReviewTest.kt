package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream

class DirectoryReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val records by lazy { temp.newFolder() }

    // 文档 ID 由提供方分配，不假设子项 URI 以父目录 URI 开头。
    private val base = "content://provider/tree/9/document/"
    private val root = base + "13"
    private val child = base + "24"
    private val leaf = base + "77"
    private val unknown = base + "50"
    private val source = TrackedFile(base + "10", "game.7z", 4096L, 42L)
    private val output = TrackedFile(base + "30", "a.txt", 10L, 55L)

    // 缺少键表示目录已不存在，值为 null 表示存在但当前无法完整列举。
    private val children = mutableMapOf<String, List<String>?>()
    private val files = mutableMapOf<String, TrackedFile>()
    private val attemptedFolders = mutableListOf<String>()
    private val deletedFiles = mutableListOf<String>()

    private fun journal() = OutputJournal(temp.newFolder()) { pending, incomplete ->
        ManualCleanup.register(records, pending, incomplete)
    }

    private fun inspect() = ManualPlan.inspect(
        records.listFiles()!!.single(),
        directoryExists = children::containsKey,
        directoryChildren = { uri ->
            assertNotEquals("不能遍历未登记内容", unknown, uri)
            children[uri]
        },
        snapshot = files::get
    )

    private fun detach(uri: String) {
        for (entry in children.entries) entry.setValue(entry.value?.filterNot { it == uri })
    }

    private fun hasDescendant(parent: String, uri: String): Boolean =
        children[parent].orEmpty().any { it == uri || hasDescendant(it, uri) }

    private fun clean(plan: ManualPlan, originals: Boolean = false) = plan.run(
        cleanOutput = true, cleanSource = originals, snapshot = files::get, canDelete = { true },
        delete = { uri ->
            assertNotEquals("未登记的文件不得删除", unknown, uri)
            deletedFiles += uri
            detach(uri)
            files.remove(uri) != null
        },
        hasDescendant = ::hasDescendant,
        deleteEmpty = { uri ->
            attemptedFolders += uri
            if (children[uri]?.isEmpty() == true) {
                children.remove(uri)
                detach(uri)
                true
            } else false
        }
    )

    private fun assertReviewOnly(plan: ManualPlan) {
        assertTrue(plan.reviewRequired)
        assertFalse(plan.hasOutput)
        assertEquals(0, plan.folderCount)
        assertEquals(0, plan.output.count)
        assertEquals(0L, plan.output.size)
    }

    @Test fun `只有已登记的空子目录时可从内到外清理整棵目录`() {
        journal().use { log ->
            for (uri in listOf(root, child, leaf)) log.directory("Game", uri)
        }
        children[root] = listOf(child)
        children[child] = listOf(leaf)
        children[leaf] = emptyList()
        val plan = inspect()
        assertTrue(plan.hasOutput)
        assertFalse(plan.reviewRequired)
        assertEquals(3, plan.folderCount)
        val result = clean(plan)
        assertEquals(listOf(leaf, child, root), attemptedFolders)
        assertEquals(3, result.folders)
        assertTrue(result.removedRoot)
        assertTrue(deletedFiles.isEmpty())
    }

    @Test fun `写完文件尚未读回就取消 仅登记目录也要提示保留未核对内容`() {
        journal().use { it.directory("Game", root) }
        children[root] = listOf(unknown)
        val plan = inspect()
        assertTrue(plan.incomplete)
        assertReviewOnly(plan)
        // 扫描后即使外部移除了文件，也不能扩大本次可清理范围。
        children[root] = emptyList()
        clean(plan)
        assertTrue(attemptedFolders.isEmpty())
        assertTrue(deletedFiles.isEmpty())
    }

    @Test fun `部分清单里只有缺失快照的记录也不能静默隐藏非空目录`() {
        journal().use {
            it.directory("Game", root)
            it.add(null)
        }
        children[root] = listOf(unknown)
        assertReviewOnly(inspect())
    }

    @Test fun `根目录已消失时仍能直接访问的旧子目录不得参与清理`() {
        journal().use {
            it.directory("Game", root)
            it.directory("Game", child)
            it.add(null)
        }
        children[child] = emptyList()
        val plan = inspect()
        assertFalse(plan.hasOutput)
        assertEquals(0, plan.folderCount)
        clean(plan)
        assertTrue(attemptedFolders.isEmpty())
        assertTrue(children.containsKey(child))
    }

    @Test fun `移走的子目录仍有原文档 ID 只列出根下剩余的空目录`() {
        journal().use {
            for (uri in listOf(root, child, leaf)) it.directory("Game", uri)
            it.add(null)
        }
        children[root] = listOf(unknown, leaf)
        children[child] = emptyList()
        children[leaf] = emptyList()
        val plan = inspect()
        assertTrue(plan.reviewRequired)
        assertEquals(1, plan.folderCount)
        assertEquals(1, clean(plan).folders)
        assertEquals(listOf(leaf), attemptedFolders)
        assertTrue(children.containsKey(child))
        assertEquals(listOf(unknown), children[root])
    }

    @Test fun `确认后空目录移出结果目录 删除前必须复查归属`() {
        journal().use {
            it.directory("Game", root)
            it.directory("Game", child)
        }
        children[root] = listOf(unknown, child)
        children[child] = emptyList()
        val plan = inspect()
        assertEquals(1, plan.folderCount)
        detach(child)
        assertEquals(0, clean(plan).folders)
        assertTrue(attemptedFolders.isEmpty())
        assertTrue(children.containsKey(child))
        assertReviewOnly(inspect())
    }

    @Test fun `确认后文件移出但快照未变 只删除仍在原目录树内的文件`() {
        val moved = output.copy(uri = base + "32", name = "b.bin")
        journal().use {
            it.directory("Game", root)
            it.directory("Game", child)
            it.add(output)
            it.add(moved)
            assertTrue(it.register(emptyList(), 0))
        }
        files[output.uri] = output
        files[moved.uri] = moved
        children[root] = listOf(child, moved.uri)
        children[child] = listOf(output.uri)
        val plan = inspect()
        assertEquals(2, plan.output.count)
        detach(moved.uri)
        assertEquals(1, clean(plan).files)
        assertEquals(listOf(output.uri), deletedFiles)
        assertEquals(moved, files[moved.uri])
        assertFalse(children.containsKey(root))
        // 后续重建同名目录时，不得把已移出的文件重新列为可清理。
        assertTrue(records.listFiles()!!.isEmpty())
    }

    @Test fun `暂时无法证明文件归属时保留清单以及目录 不允许重建后重放`() {
        journal().use { log ->
            log.directory("Game", root)
            log.add(output)
            assertTrue(log.register(emptyList(), 0))
        }
        files[output.uri] = output
        children[root] = listOf(output.uri)
        val before = inspect()
        val result = before.run(true, false, files::get, { true }, { error("不能删除") },
            hasDescendant = { _, _ -> null }, deleteEmpty = { error("不能删除目录") })
        assertFalse(result.removedRoot)
        assertEquals(0, result.files)
        assertEquals(1, inspect().output.count)
    }

    @Test fun `混合目录仅清理空兄弟目录 未核对内容和祖先留下供再次查看`() {
        journal().use { log ->
            for (uri in listOf(root, child, leaf)) log.directory("Game", uri)
        }
        children[root] = listOf(child, leaf)
        children[child] = listOf(unknown)
        children[leaf] = emptyList()
        val plan = inspect()
        assertTrue(plan.reviewRequired)
        assertTrue(plan.hasOutput)
        assertEquals(1, plan.folderCount)
        val result = clean(plan)
        assertEquals(1, result.folders)
        assertFalse(result.removedRoot)
        assertEquals(listOf(leaf), attemptedFolders)
        assertEquals(listOf(unknown), children[child])
        assertReviewOnly(inspect())
    }

    @Test fun `子目录查询不完整时祖先不得计为空 恢复访问后重新核对`() {
        journal().use {
            it.directory("Game", root)
            it.directory("Game", child)
        }
        children[root] = listOf(child)
        children[child] = null
        assertReviewOnly(inspect())
        children[child] = emptyList()
        val recovered = inspect()
        assertFalse(recovered.reviewRequired)
        assertEquals(2, recovered.folderCount)
    }

    @Test fun `确认后用户新增文件 删除前复核跳过并保留复查提示`() {
        journal().use { it.directory("Game", root) }
        children[root] = emptyList()
        val plan = inspect()
        assertEquals(1, plan.folderCount)
        children[root] = listOf(unknown)
        val result = clean(plan)
        assertEquals(0, result.folders)
        assertFalse(result.removedRoot)
        assertEquals(listOf(unknown), children[root])
        assertTrue(deletedFiles.isEmpty())
        assertReviewOnly(inspect())
    }

    @Test fun `部分文件变动时仅已核对的文件可选 另提示复查其余内容`() {
        val other = output.copy(uri = base + "32", name = "b.bin")
        files[output.uri] = output
        files[other.uri] = other.copy(modified = other.modified + 1)
        children[root] = listOf(output.uri, other.uri)
        journal().use { log ->
            log.directory("Game", root)
            log.add(output)
            log.add(other)
            assertTrue(log.register(emptyList(), 0))
        }
        val plan = inspect()
        assertTrue(plan.reviewRequired)
        assertEquals(listOf(output.name), plan.output.names)
        assertEquals(1, clean(plan).files)
        assertEquals(listOf(output.uri), deletedFiles)
        assertTrue(files.containsKey(other.uri))
        assertReviewOnly(inspect())
    }

    @Test fun `清完已核对的文件后仍有缺失快照的文件 保留未完成目录记录`() {
        journal().use {
            it.directory("Game", root)
            it.add(output)
            it.add(null)
        }
        files[output.uri] = output
        children[root] = listOf(output.uri, unknown)
        assertEquals(1, clean(inspect()).files)
        assertEquals(listOf(output.uri), deletedFiles)
        assertEquals(listOf(unknown), children[root])
        val remaining = inspect()
        assertTrue(remaining.incomplete)
        assertReviewOnly(remaining)
    }

    @Test fun `普通批次确认后新增内容 清完最后一个文件仍可查看剩余目录`() {
        journal().use {
            it.directory("Game", root)
            it.add(output)
            assertTrue(it.register(emptyList(), 0))
        }
        files[output.uri] = output
        children[root] = listOf(output.uri)
        val plan = inspect()
        children[root] = listOf(output.uri, unknown)
        assertEquals(1, clean(plan).files)
        assertEquals(listOf(unknown), children[root])
        assertReviewOnly(inspect())
    }

    @Test fun `结果目录授权失效不应隐藏仍可核对的原包`() {
        journal().use {
            it.directory("Game", root)
            it.add(output)
            assertTrue(it.register(listOf(source), 1))
        }
        files[source.uri] = source
        val plan = ManualPlan.inspect(records.listFiles()!!.single(),
            directoryExists = { throw SecurityException() }, snapshot = files::get)
        assertFalse(plan.hasOutput)
        assertEquals(listOf(source.name), plan.source.names)
        assertEquals(1, clean(plan, originals = true).files)
        assertEquals(listOf(source.uri), deletedFiles)
        assertTrue(attemptedFolders.isEmpty())
    }

    @Test fun `列举抛错时保留目录 且协程取消继续传播`() {
        journal().use { it.directory("Game", root) }
        val record = records.listFiles()!!.single()
        val plan = ManualPlan.inspect(record, directoryChildren = { throw java.io.IOException() }, snapshot = files::get)
        assertReviewOnly(plan)
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            ManualPlan.inspect(record, directoryChildren = { throw java.util.concurrent.CancellationException() },
                snapshot = files::get)
        }
    }

    @Test fun `已不存在的目录不提示待复查也不列为可清理`() {
        journal().use { it.directory("Game", root) }
        val gone = inspect()
        assertFalse(gone.reviewRequired)
        assertFalse(gone.hasOutput)
        assertEquals(0, gone.folderCount)
    }

    @Test fun `清理后仅为原卷保留的根 URI 即使有同名新目录也永远不能参与删除`() {
        for (withFile in listOf(false, true)) {
            files[source.uri] = source
            if (withFile) files[output.uri] = output
            children[root] = if (withFile) listOf(output.uri) else emptyList()
            journal().use { log ->
                log.directory("Game", root)
                if (withFile) log.add(output)
                assertTrue(log.register(listOf(source), 1))
            }
            val first = inspect()
            assertTrue(first.hasOutput)
            assertEquals(1, first.source.count)
            assertTrue(clean(first).removedRoot)
            assertFalse(children.containsKey(root))

            // 本地存储的文档 ID 可能是路径。用户新建同名空目录，提供方复用相同 URI。
            children[root] = emptyList()
            attemptedFolders.clear()
            deletedFiles.clear()
            val sourcesOnly = inspect()
            assertEquals(1, sourcesOnly.source.count)
            assertFalse(sourcesOnly.hasOutput)
            assertFalse(sourcesOnly.reviewRequired)
            assertEquals(0, sourcesOnly.folderCount)
            clean(sourcesOnly, originals = true)
            assertEquals(listOf(source.uri), deletedFiles)
            assertTrue(attemptedFolders.isEmpty())
            assertTrue(children.containsKey(root))
        }
    }

    @Test fun `没有目录标志的旧版原卷清单不得把复用路径纳入清理`() {
        files[source.uri] = source
        children[root] = emptyList()
        DataOutputStream(ManualPlan.newFile(records).outputStream().buffered()).use { out ->
            InstallCleanupPlan.Writer(out).finish(listOf(root), listOf(source), 1)
            out.writeUTF("Game")
        }
        val plan = inspect()
        assertEquals(1, plan.source.count)
        assertFalse(plan.reviewRequired)
        assertFalse(plan.hasOutput)
        clean(plan, originals = true)
        assertTrue(attemptedFolders.isEmpty())
        assertTrue(children.containsKey(root))
    }
}
