package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class InstallCleanupTest {
    private fun file(uri: String) = TrackedFile(uri, uri.substringAfterLast('/'), 80, 1234)
    private val apk = file("out/app.apk")
    private val note = file("out/docs/readme.txt")
    private val parts = listOf(file("AZ.7z.001删"), file("AZ.7z.002"))
    @get:Rule val temp = TemporaryFolder()
    private val plan = InstallCleanupPlan(listOf(apk), listOf("out", "out/docs"), parts, parts.size)
    private val current = (plan.apks + note + parts).associateBy { it.uri }.toMutableMap()
    private val deleted = mutableListOf<String>()
    private val directories = mutableListOf<String>()

    @Test
    fun `重启后仍能恢复精确文件和目录清单`() {
        val bytes = ByteArrayOutputStream()
        val writer = InstallCleanupPlan.Writer(bytes)
        writer.add(apk)
        writer.add(note)
        writer.finish(plan.directories, parts, parts.size)
        val all = mutableListOf<TrackedFile>()
        val restored = InstallCleanupPlan.readFrom(bytes.toByteArray().inputStream()) { all.add(it) }
        assertEquals(plan, restored)
        assertEquals(listOf(apk, note), all)
    }

    @Test
    fun `十万条清理记录逐条读写 仅保留 APK 索引`() {
        val record = temp.newFile("batch")
        record.outputStream().buffered().use { output ->
            val writer = InstallCleanupPlan.Writer(output)
            writer.add(apk)
            val path = "a".repeat(160)
            repeat(100_000) { writer.add(file("out/$path/$it.txt")) }
            writer.finish(plan.directories, parts, parts.size)
        }
        var count = 0
        record.inputStream().buffered().use { input ->
            assertEquals(plan, InstallCleanupPlan.readFrom(input) { count++ })
        }
        assertEquals(100_001, count)
    }

    private fun finish(
        target: String = apk.uri,
        enabled: Boolean = true,
        confirmed: Boolean = true,
        batch: InstallCleanupPlan = plan,
        installed: Set<String> = emptySet()
    ) = batch.afterInstall(
        target, enabled, confirmed, installed, current::get,
        forEachOutput = { visit -> (batch.apks + note).forEach(visit) },
        deleteFile = { deleted.add(it) },
        deleteIfEmpty = { directories.add(it); it != "out" }
    )

    @Test
    fun `关闭选项 未确认安装 别的 APK 和更新包都不触发清理`() {
        assertEquals(CleanupResult.Keep, finish(enabled = false))
        assertEquals(CleanupResult.Keep, finish(confirmed = false))
        assertEquals(CleanupResult.Keep, finish(target = "other/app.apk"))
        assertEquals(CleanupResult.Keep, finish(target = "update.apk"))
        assertEquals(CleanupResult.Keep, finish(target = note.uri))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    @Test
    fun `安装成功仅删除本批次创建的文件与准确的原分卷 再从内向外清空目录`() {
        current["out/自己的文件.txt"] = file("out/自己的文件.txt")
        current["AZ.7z.003"] = file("AZ.7z.003")
        val result = finish() as CleanupResult.Done
        assertEquals(listOf(apk.uri, note.uri) + parts.map { it.uri }, deleted)
        assertEquals(listOf("out/docs", "out"), directories)
        assertFalse(result.rootRemoved)
        assertEquals(4, result.deleted)
    }

    @Test
    fun `同一批次多个安装包需要全部确认成功`() {
        val second = file("out/b.APK")
        current[second.uri] = second
        val batch = plan.copy(apks = plan.apks + second)
        val pending = finish(batch = batch) as CleanupResult.Wait
        assertEquals(1, pending.remaining)
        assertTrue(deleted.isEmpty())
        assertTrue(finish(second.uri, batch = batch, installed = pending.installed) is CleanupResult.Done)
        assertEquals(5, deleted.size)
    }

    @Test
    fun `安装包被替换时整批保留`() {
        current[apk.uri] = apk.copy(modified = 9999)
        assertEquals(CleanupResult.Keep, finish())
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `跳过改动的输出文件 有一卷被替换则保留整组压缩包`() {
        current[note.uri] = note.copy(size = 99)
        current[parts[0].uri] = parts[0].copy(modified = 9999)
        val result = finish() as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        assertEquals(3, result.kept)
        assertEquals(null, result.retryState)
    }

    private fun attempt(
        retryState: String? = null,
        denied: Set<String> = emptySet(),
        confirmed: Boolean = true,
        installed: Set<String> = if (retryState == null) emptySet() else setOf(apk.uri)
    ) = plan.afterInstall(
        apk.uri, true, confirmed, installed, current::get,
        forEachOutput = { visit -> listOf(apk, note).forEach(visit) },
        deleteFile = { path ->
            if (path in denied) false else {
                deleted.add(path)
                current.remove(path) != null
            }
        },
        deleteIfEmpty = { dir -> current.keys.none { it.startsWith("$dir/") } },
        retryState = retryState
    )

    @Test
    fun `部分删除后重试只处理尚未删除的条目和剩余分卷`() {
        val first = attempt(denied = setOf(note.uri, parts.last().uri)) as CleanupResult.Done
        assertEquals(2, first.deleted)
        val state = requireNotNull(first.retryState)
        // 用户放回完全相同的副本，连修改时间都未变，已删除的记录仍不能再次使用。
        current[apk.uri] = apk
        current[parts.first().uri] = parts.first()
        deleted.clear()
        val retry = attempt(state) as CleanupResult.Done
        assertEquals(listOf(note.uri, parts.last().uri), deleted)
        assertEquals(2, retry.deleted)
        assertEquals(0, retry.kept)
        assertEquals(null, retry.retryState)
    }

    @Test
    fun `无权限时保留重试信息 缺少回执不能重试`() {
        val first = attempt(denied = current.keys.toSet()) as CleanupResult.Done
        val state = requireNotNull(first.retryState)
        assertEquals(0, first.deleted)
        assertEquals(CleanupResult.Keep, attempt(state, confirmed = false))
        assertEquals(CleanupResult.Keep, attempt(state, installed = emptySet()))
        assertTrue(deleted.isEmpty())
        val retry = attempt(state) as CleanupResult.Done
        assertEquals(4, retry.deleted)
        assertEquals(null, retry.retryState)
    }

    @Test
    fun `安装后失去读取权限 重新授权仍需先核对全部安装包`() {
        current.remove(apk.uri)
        assertEquals(CleanupResult.Unavailable, attempt())
        assertTrue(deleted.isEmpty())
        current[apk.uri] = apk.copy(modified = apk.modified + 1)
        assertEquals(CleanupResult.Keep, attempt(retryState = ""))
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `仅空目录删除失败时重试不会再清理文件或已删除目录`() {
        fun clean(retryState: String?) = plan.afterInstall(
            apk.uri, true, true, setOf(apk.uri), current::get,
            forEachOutput = { visit -> listOf(apk, note).forEach(visit) },
            deleteFile = { deleted.add(it) },
            deleteIfEmpty = { dir ->
                directories.add(dir)
                if (dir == "out" && retryState == null) null else true
            },
            retryState = retryState
        ) as CleanupResult.Done
        val first = clean(null)
        assertEquals(4, first.deleted)
        directories.clear()
        deleted.clear()
        val last = clean(requireNotNull(first.retryState))
        assertEquals(listOf("out"), directories)
        assertTrue(deleted.isEmpty())
        assertTrue(last.rootRemoved)
        assertEquals(null, last.retryState)
    }

    @Test
    fun `重试跳过有改动的文件 再次失败仍可重试`() {
        val first = attempt(denied = setOf(apk.uri, note.uri)) as CleanupResult.Done
        current[note.uri] = note.copy(modified = 5678)
        val second = attempt(requireNotNull(first.retryState), setOf(apk.uri)) as CleanupResult.Done
        current[note.uri] = note
        deleted.clear()
        val last = attempt(requireNotNull(second.retryState)) as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        assertEquals(null, last.retryState)
    }
}
