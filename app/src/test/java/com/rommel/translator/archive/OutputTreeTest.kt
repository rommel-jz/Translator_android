package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OutputTreeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `只有空目录的 ZIP 也能解出有效内容`() {
        val zip = temp.newFile("dirs.zip")
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("game/saves/"))
            it.closeEntry()
        }
        val out = temp.newFolder()
        assertTrue(ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, zip.name, null, out) { _, _ -> })
        assertTrue(File(out, "game/saves").isDirectory)
    }

    @Test
    fun `写到目标目录时保留空目录和所有层级`() {
        val source = temp.newFolder()
        File(source, "game/saves/slot1").mkdirs()
        File(source, "game/start.txt").writeText("start")
        File(source, "empty").mkdir()
        val root = temp.newFolder()
        val folders = writeOutputTree(source, root, { parent, name ->
            File(parent, name).apply { check(mkdir()) }
        }) { parent, file -> file.copyTo(File(parent, file.name)) }
        assertEquals("start", File(root, "game/start.txt").readText())
        assertTrue(File(root, "game/saves/slot1").isDirectory)
        assertTrue(File(root, "empty").isDirectory)
        assertEquals(root, folders.first())
        assertEquals(5, folders.size)
        assertTrue(folders.indexOf(File(root, "game")) < folders.indexOf(File(root, "game/saves")))
    }

    private val first = TrackedFile("out/1", "1", 13L, 100L)
    private val second = TrackedFile("out/2", "2", 18L, 101L)
    private val records by lazy { temp.newFolder() }

    private fun journal() = OutputJournal(temp.newFolder()) { pending, incomplete ->
        ManualCleanup.register(records, pending, incomplete)
    }

    private fun onlyPlan(current: Map<String, TrackedFile>) =
        ManualPlan.inspect(records.listFiles()!!.single(), directoryChildren = {
            if (it == "out") listOf("out/empty") else emptyList()
        }, snapshot = current::get)

    @Test fun `保留续解进度的中断不能把待复用的文件登记为残留`() {
        var interrupted = false
        OutputJournal(temp.newFolder(), { interrupted }) { file, partial ->
            ManualCleanup.register(records, file, partial)
        }.use {
            it.directory("Game", "out")
            it.add(first)
            interrupted = true
        }
        assertTrue(records.listFiles()!!.isEmpty())
    }

    @Test
    fun `写出中取消只登记已写文件 清理时保留用户改动和后来新增的文件`() {
        val failure = runCatching {
            journal().use {
                it.directory("Game", "out")
                it.add(first)
                it.add(second)
                throw CancellationException()
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        val files = mutableMapOf(first.uri to first, second.uri to second)
        val plan = onlyPlan(files)
        assertTrue(plan.incomplete)
        assertEquals("Game", plan.title)
        assertEquals(0, plan.source.count)
        assertEquals(31L, plan.output.size)
        files[second.uri] = second.copy(modified = 500)
        files["out/new"] = first.copy(uri = "out/new")
        val result = plan.run(true, true, files::get, { true }, { files.remove(it) != null },
            { root, file -> file.startsWith("$root/") }, deleteEmpty = { files.isEmpty() })
        assertFalse(result.removedRoot)
        assertEquals(13L, result.bytes)
        assertEquals(setOf("out/2", "out/new"), files.keys)
    }

    @Test
    fun `输出失败或无法核对部分文件仍保留其余记录 失败重试不丢失未完成标识`() {
        val failure = runCatching {
            journal().use {
                it.directory("Game", "out")
                it.add(first)
                it.add(null)
                it.add(second)
                throw IOException("空间不足")
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        val files = listOf(first, second).associateBy { it.uri }
        val plan = onlyPlan(files)
        assertEquals(2, plan.output.count)
        plan.run(true, false, files::get, { true }, { it == first.uri }, { _, _ -> true }, deleteEmpty = { false })
        val retry = onlyPlan(files)
        assertTrue(retry.incomplete)
        assertEquals(listOf("2"), retry.output.names)
    }

    @Test
    fun `创建目录后首个文件写入失败仍可选择空目录并从内向外清理`() {
        journal().use {
            it.directory("Game", "out")
            it.directory("Game", "out/empty")
        }
        val plan = onlyPlan(emptyMap())
        assertEquals(2, plan.folderCount)
        val deleted = mutableListOf<String>()
        val result = plan.run(true, false, { null }, { false }, { false }, { _, _ -> true }) { deleted.add(it) }
        assertEquals(listOf("out/empty", "out"), deleted)
        assertTrue(result.removedRoot)
    }

    @Test
    fun `正常发布只有一份普通清单并保留原包选项`() {
        val files = listOf(first, second).associateBy { it.uri }
        journal().use {
            it.directory("Game", "out")
            it.add(first)
            assertTrue(it.register(listOf(second), 1))
        }
        val plan = onlyPlan(files)
        assertFalse(plan.incomplete)
        assertEquals(1, plan.source.count)
        assertEquals(1, plan.output.count)
    }

    @Test
    fun `安装管理的批次不会同时登记到清理中心`() {
        val apk = first.copy(name = "sample.apk")
        var registered = emptyList<String>()
        journal().use { log ->
            log.directory("Game", "out")
            log.add(apk)
            assertTrue(log.register(listOf(second), 1) { file, apks ->
                val plan = file.inputStream().use { InstallCleanupPlan.readFrom(it) }
                assertEquals(listOf(second), plan.sources)
                registered = apks
                true
            })
        }
        assertEquals(listOf(first.uri), registered)
        assertTrue(records.listFiles()!!.isEmpty())
    }

    @Test
    fun `元数据缺失禁止自动清理 只登记可核对的输出`() {
        journal().use {
            it.directory("Game", "out")
            it.add(first)
            it.add(null)
            assertFalse(it.register(listOf(second), 1))
        }
        val plan = onlyPlan(listOf(first, second).associateBy { it.uri })
        assertEquals(1, plan.output.count)
        assertEquals(0, plan.source.count)
        assertTrue(plan.incomplete)
    }
}
