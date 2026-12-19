package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

class OutputLocationTest {
    @get:Rule val temp = TemporaryFolder()
    private val root = "content://provider/tree/9/document/13"
    private val location = OutputLocation("42", "游戏 (2)")
    private val apk = TrackedFile("apk", "app.apk", 80, 1234)
    private val note = TrackedFile("note", "说明.txt", 20, 1234)
    private val source = TrackedFile("source", "游戏.7z", 99, 1234)
    private val files = listOf(apk, note, source).associateBy { it.uri }
    private val batch = InstallCleanupPlan(listOf(apk), listOf(root), listOf(source), 1, location)
    private val attempted = mutableListOf<String>()

    @Test fun `旧版清单没有位置信息 读取时不能吃掉手动清理标题`() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(1)
            it.writeBoolean(false)
            it.writeInt(1)
            it.writeUTF(root)
            it.writeInt(0)
            it.writeInt(0)
            it.writeUTF("旧标题")
        }
        DataInputStream(bytes.toByteArray().inputStream()).use {
            val plan = InstallCleanupPlan.readFrom(it)
            assertNull(plan.location)
            assertEquals(listOf(root), plan.directories)
            assertEquals("旧标题", it.readUTF())
        }
    }

    @Test fun `新版清单保留实际父目录 ID 和避让重名后的根目录名`() {
        val bytes = ByteArrayOutputStream()
        val writer = InstallCleanupPlan.Writer(bytes)
        writer.add(apk)
        writer.finish(batch.directories, batch.sources, 1, location = location)
        val data = bytes.toByteArray()
        assertEquals(2, DataInputStream(data.inputStream()).readInt())
        assertEquals(batch, InstallCleanupPlan.readFrom(data.inputStream()))
    }

    private fun matches(result: Boolean?): (String, OutputLocation?) -> Boolean? = { uri, saved ->
        assertEquals(root, uri)
        assertEquals(location, saved)
        result
    }

    private fun partial(): File {
        val folder = temp.newFolder()
        OutputJournal(temp.newFolder(), parentId = location.parentId) { pending, incomplete ->
            ManualCleanup.register(folder, pending, incomplete)
        }.use {
            it.directory(location.name, root)
            it.directory("子目录", "child")
            it.add(apk)
            it.add(note)
        }
        return folder.listFiles()!!.single()
    }

    private fun clean(plan: ManualPlan, sameRoot: Boolean?) = plan.run(
        cleanOutput = true, cleanSource = false, snapshot = files::get, canDelete = { true },
        delete = { attempted.add(it); it == apk.uri }, hasDescendant = { _, _ -> true },
        rootMatches = matches(sameRoot), deleteEmpty = { attempted.add(it) }
    )

    @Test fun `未完成清单只记首次根名 部分删除后仍保留原位置`() {
        val record = partial()
        val plan = ManualPlan.inspect(record, rootMatches = matches(true), snapshot = files::get)
        assertEquals(location.name, plan.title)
        assertEquals(1, clean(plan, true).files)
        val remaining = record.parentFile!!.listFiles()!!.single()
        assertEquals(location, remaining.inputStream().use { InstallCleanupPlan.readFrom(it) }.location)
        val retry = ManualPlan.inspect(remaining, rootMatches = matches(true), snapshot = files::get)
        assertTrue(retry.incomplete)
        assertEquals(listOf(note.name), retry.output.names)
    }

    @Test fun `整棵目录移走或位置无法确认时不允许勾选 扫描后再移走也不删除`() {
        for (status in listOf(false, null)) {
            val record = partial()
            assertFalse(ManualPlan.inspect(record, rootMatches = matches(status), snapshot = files::get).hasOutput)
            val plan = ManualPlan.inspect(record, rootMatches = matches(true), snapshot = files::get)
            assertEquals(2, plan.output.count)
            assertEquals(0, clean(plan, status).files)
            assertTrue(attempted.isEmpty())
        }
    }

    private fun install(retry: String? = null, check: (String, OutputLocation?) -> Boolean?) =
        batch.afterInstall(apk.uri, true, true, setOf(apk.uri), files::get,
            forEachOutput = { it(apk) }, hasDescendant = { _, _ -> true }, rootMatches = check,
            beginCleanup = { true }, deleteFile = { attempted.add(it); it != source.uri || retry != null },
            deleteIfEmpty = { attempted.add(it) }, retryState = retry)

    @Test fun `安装成功但整棵目录移走则保留 暂时无法核对则允许重试`() {
        assertEquals(CleanupResult.Keep, install(check = matches(false)))
        assertEquals(CleanupResult.Unavailable, install(check = matches(null)))
        assertTrue(attempted.isEmpty())
    }

    @Test fun `根目录已删后单独重试原卷 不再访问旧位置`() {
        val first = install(check = matches(true)) as CleanupResult.Done
        assertTrue(first.rootRemoved)
        attempted.clear()
        val last = install(requireNotNull(first.retryState)) { _, _ -> error("根已删除") } as CleanupResult.Done
        assertEquals(listOf(source.uri), attempted)
        assertNull(last.retryState)
    }
}
