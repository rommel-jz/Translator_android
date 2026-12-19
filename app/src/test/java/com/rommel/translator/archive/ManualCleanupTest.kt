package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File

class ManualCleanupTest {
    @get:Rule val temp = TemporaryFolder()
    private val outputs = listOf("app.apk", "说明.txt").map { TrackedFile("out/$it", it, 31L, 100L) }
    private val sources = listOf("x.7z.001", "x.7z.002").map { TrackedFile(it, it, 123L, 109L) }
    private val current = (outputs + sources).associateBy { it.uri }.toMutableMap()
    private val removed = mutableListOf<String>()

    private fun manifest(): File {
        val file = temp.newFile()
        DataOutputStream(file.outputStream().buffered()).use { stream ->
            val writer = InstallCleanupPlan.Writer(stream)
            outputs.forEach(writer::add)
            writer.finish(listOf("out"), sources, sources.size)
            stream.writeUTF("压缩包_extracted")
        }
        return file
    }

    private fun clean(plan: ManualPlan, outputs: Boolean, sources: Boolean, fail: String = "") =
        plan.run(outputs, sources, current::get, { true }, { uri ->
            if (uri == fail) false else {
                removed.add(uri)
                current.remove(uri) != null
            }
        }, { root, file -> file.startsWith("$root/") }, deleteEmpty = { dir -> current.keys.none { it.startsWith("$dir/") } })

    @Test
    fun `预览和未勾选都不删除 仅勾选原卷时不碰结果`() {
        val plan = ManualPlan.inspect(manifest(), snapshot = current::get)
        assertEquals(62L, plan.output.size)
        assertEquals(246L, plan.source.size)
        assertEquals("压缩包_extracted", plan.title)
        clean(plan, false, false)
        assertTrue(removed.isEmpty())
        val result = clean(plan, false, true)
        assertEquals(2, result.files)
        assertEquals(sources.map { it.uri }, removed)
        assertFalse(result.removedRoot)
    }

    @Test
    fun `未列入确认的文件 即使恢复访问也不应删除`() {
        current.remove(outputs.first().uri)
        val plan = ManualPlan.inspect(manifest(), snapshot = current::get)
        assertEquals(1, plan.output.count)
        current[outputs.first().uri] = outputs.first()
        current["out/new.txt"] = outputs.last().copy(uri = "out/new.txt")
        val result = clean(plan, true, false)
        assertFalse(result.removedRoot)
        assertEquals(listOf(outputs.last().uri), removed)
    }

    @Test
    fun `确认后原卷或输出变化不再删除 清单不会重放`() {
        val file = manifest()
        val plan = ManualPlan.inspect(file, snapshot = current::get)
        current[sources.last().uri] = sources.last().copy(size = 11)
        current[outputs.first().uri] = outputs.first().copy(modified = 55)
        clean(plan, true, true)
        assertEquals(listOf(outputs.last().uri), removed)
        current[outputs.last().uri] = outputs.last()
        assertTrue(runCatching { clean(plan, true, true) }.isFailure)
        assertEquals(listOf(outputs.last().uri), removed)
    }

    @Test
    fun `一部分删除失败时仅未删除的条目可再次选择`() {
        val file = manifest()
        val plan = ManualPlan.inspect(file, snapshot = current::get)
        val first = clean(plan, true, false, outputs.last().uri)
        assertEquals(1, first.files)
        current[outputs.first().uri] = outputs.first()
        val retry = ManualPlan.inspect(file.parentFile!!.listFiles()!!.single(), snapshot = current::get)
        assertEquals(1, retry.output.count)
        assertEquals(2, retry.source.count)
        removed.clear()
        clean(retry, true, false)
        assertEquals(listOf(outputs.last().uri), removed)
    }

    @Test
    fun `没有完整原卷清单时禁用原卷删除`() {
        current.remove(sources.first().uri)
        val plan = ManualPlan.inspect(manifest(), snapshot = current::get)
        assertEquals(0, plan.source.count)
        current[sources.first().uri] = sources.first()
        clean(plan, false, true)
        assertTrue(removed.isEmpty())
    }

    @Test
    fun `重复解压同组原包时不重复统计原包`() {
        val seen = mutableSetOf<String>()
        val first = ManualPlan.inspect(manifest(), seen, snapshot = current::get)
        val second = ManualPlan.inspect(manifest(), seen, snapshot = current::get)
        assertEquals(2, first.source.count)
        assertEquals(0, second.source.count)
        assertEquals(2, second.output.count)
    }

    @Test
    fun `只清理二十四小时前已知目录的缓存 跳过新文件和更新包`() {
        val root = temp.newFolder()
        val now = System.currentTimeMillis()
        fun old(path: String) = File(root, path).apply {
            parentFile?.mkdirs()
            writeText("test")
            assertTrue(setLastModified(now - 90_000_000L))
        }
        val archive = old("share_tmp/result.zip")
        val partial = old("extract_work/archive.tmp")
        old("update/update.apk")
        old("open_tmp/other.apk")
        old("download.zip")
        File(root, "share_tmp/new.zip").writeText("test")
        val candidates = ManualCleanup.idleCache(root, now)
        assertEquals(setOf(archive.path, partial.path), candidates.map { it.uri }.toSet())
        assertEquals(8L, ManualCleanup.Selection(cache = candidates).size)
        assertEquals(0, ManualCleanup.Selection().files)
    }

    @Test
    fun `缓存清理不跟随指向目录外的符号链接`() {
        val root = temp.newFolder()
        val source = temp.newFile().apply { writeText("keep") }
        val link = File(root, "share_tmp/link.zip").also { it.parentFile!!.mkdirs() }
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), source.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            if (File.separatorChar != '\\') throw e
            org.junit.Assume.assumeNoException("本机 Windows 未授予符号链接权限", e)
        }
        assertTrue(ManualCleanup.idleCache(root, System.currentTimeMillis() + 90_000_000L).isEmpty())
        assertEquals("keep", source.readText())
    }

    @Test
    fun `只保留最新二十份清单 不操作用户文件`() {
        val folder = temp.newFolder()
        val original = File(folder, "original.7z").apply { writeText("safe") }
        repeat(24) { n ->
            val pending = temp.newFile().apply {
                writeText(n.toString())
                setLastModified((n + 1) * 10000L)
            }
            assertTrue(ManualCleanup.register(folder, pending))
        }
        val saved = folder.listFiles()!!.filter { it.extension == "list" }
        assertEquals(20, saved.size)
        assertEquals(4, saved.minOf { it.readText().toInt() })
        assertEquals("safe", original.readText())
    }
}
