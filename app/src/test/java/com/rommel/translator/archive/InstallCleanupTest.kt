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
    // 同一授权树内移动后文档 ID 与快照可以不变。null 表示此次无法确认位置。
    private val membership = mutableMapOf<String, Boolean?>()

    private fun hasDescendant(root: String, id: String): Boolean? {
        assertEquals("out", root)
        assertFalse("原卷不应按输出目录判断归属", parts.any { it.uri == id })
        return if (id in membership) membership[id] else id != root
    }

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
        hasDescendant = ::hasDescendant,
        beginCleanup = { true },
        rootMatches = { _, _ -> true },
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

    @Test
    fun `全部输出仍匹配但有一个分卷被替换时也要保留整组原卷`() {
        current[parts.last().uri] = parts.last().copy(modified = 9999)
        val result = finish() as CleanupResult.Done
        assertEquals(listOf(apk.uri, note.uri), deleted)
        assertEquals(2, result.kept)
        assertEquals(null, result.retryState)
    }

    @Test
    fun `旧版仅已清空子目录且根仍有用户文件 不能重试删除重建子目录里的新文件`() {
        // 0x37 涵盖所有原卷、子目录和 APK，根与 note 尚未处理。
        current["out/keep"] = file("out/keep")
        val last = attempt(retryState = "Nw==") as CleanupResult.Done
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
        assertEquals(note, current[note.uri])
        assertEquals(null, last.retryState)
    }

    @Test
    fun `待重试的 APK 移出结果目录时不再处理其余文件或原卷`() {
        val first = attempt(denied = current.keys.toSet()) as CleanupResult.Done
        membership[apk.uri] = false
        assertEquals(CleanupResult.Keep, attempt(requireNotNull(first.retryState)))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    @Test
    fun `还有待核对文件时 不触碰看起来已经空了的目录`() {
        current.remove(note.uri)
        val first = attempt() as CleanupResult.Done
        assertFalse(first.rootRemoved)
        assertTrue(directories.isEmpty())
        assertTrue(first.retryState != null)
    }

    @Test
    fun `进度标记不能保存时不允许发出任何删除请求`() {
        assertEquals(CleanupResult.Keep, attempt(beginCleanup = { false }))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    @Test
    fun `中断时旧进度仍在也不能用同一清单删除放回的文件`() {
        var inUse = false
        fun claim(): Boolean {
            if (inUse) return false
            inUse = true
            return true
        }
        val initial = attempt(denied = current.keys.toSet()) as CleanupResult.Done
        val stale = requireNotNull(initial.retryState)
        val step = attempt(stale, beginCleanup = ::claim, denied = setOf(note.uri)) as CleanupResult.Done
        assertTrue(step.deleted > 0)
        assertTrue(inUse)
        // 模拟收到删除成功后未能提交新位图。旧进度无法重新认领。
        current[apk.uri] = apk
        deleted.clear()
        directories.clear()
        assertEquals(CleanupResult.Keep, attempt(stale, beginCleanup = ::claim))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    private fun attempt(
        retryState: String? = null,
        denied: Set<String> = emptySet(),
        confirmed: Boolean = true,
        beginCleanup: () -> Boolean = { true },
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
        hasDescendant = ::hasDescendant,
        deleteIfEmpty = { dir ->
            directories.add(dir)
            current.keys.none { it.startsWith("$dir/") && membership[it] != false }
        },
        beginCleanup = beginCleanup,
        rootMatches = { _, _ -> true },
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
            hasDescendant = ::hasDescendant,
            beginCleanup = { true },
            rootMatches = { _, _ -> true },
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

    @Test
    fun `已有回执的另一 APK 移出结果目录 最后一份回执到达时整批保留`() {
        val other = file("out/other.apk")
        current[other.uri] = other
        membership[other.uri] = false
        val batch = plan.copy(apks = listOf(apk, other))
        assertEquals(CleanupResult.Keep, finish(batch = batch, installed = setOf(other.uri)))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    @Test
    fun `安装包归属暂时无法确认 重试时发现已移出也不能清理`() {
        membership[apk.uri] = null
        assertEquals(CleanupResult.Unavailable, attempt())
        membership[apk.uri] = false
        assertEquals(CleanupResult.Keep, attempt(retryState = ""))
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
    }

    @Test
    fun `子目录和文件移出后未改变快照 不能删除它们或原卷`() {
        membership[note.uri] = false
        membership["out/docs"] = false
        val result = attempt() as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        assertFalse("不能尝试清理已移出的子目录", "out/docs" in directories)
        assertEquals(note, current[note.uri])
        assertEquals(null, result.retryState)
    }

    @Test
    fun `只有空子目录移出时不能仅凭目录为空就删除`() {
        membership["out/empty"] = false
        val batch = plan.copy(directories = plan.directories + "out/empty")
        finish(batch = batch)
        assertFalse("不能触碰已移出的空目录", "out/empty" in directories)
        assertTrue("正常目录仍应清理", "out/docs" in directories)
    }

    @Test
    fun `已移出的普通文件放回原目录 重试仍跳过该文件和原卷`() {
        membership[note.uri] = false
        val first = attempt(denied = setOf(apk.uri)) as CleanupResult.Done
        assertTrue(deleted.isEmpty())
        membership[note.uri] = true
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        assertEquals(null, last.retryState)
    }

    @Test
    fun `普通文件被改写后即使恢复原快照也永久保留原卷`() {
        current[note.uri] = note.copy(modified = 1235)
        val first = attempt(denied = setOf(apk.uri)) as CleanupResult.Done
        assertTrue(deleted.isEmpty())
        current[note.uri] = note
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        assertEquals(null, last.retryState)
    }

    @Test
    fun `重试时发现文件和子目录已移出 不得删除剩余分卷`() {
        val first = attempt(denied = setOf(note.uri, parts.last().uri)) as CleanupResult.Done
        assertEquals(listOf(apk.uri, parts.first().uri), deleted)
        deleted.clear()
        directories.clear()
        membership[note.uri] = false
        membership["out/docs"] = false
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertTrue(deleted.isEmpty())
        assertFalse("不能重试删除已移出的子目录", "out/docs" in directories)
        assertEquals(null, last.retryState)
    }

    @Test
    fun `普通文件归属暂不可查 先保留原卷 恢复后再清理`() {
        membership[note.uri] = null
        val first = attempt() as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        membership[note.uri] = true
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertEquals(listOf(apk.uri, note.uri) + parts.map { it.uri }, deleted)
        assertEquals(null, last.retryState)
    }

    @Test
    fun `普通文件快照暂时缺失 即使位置无误也须先保留原卷`() {
        val extra = file("out/docs/user.txt")
        current[extra.uri] = extra
        current.remove(note.uri)
        val first = attempt() as CleanupResult.Done
        assertEquals(listOf(apk.uri), deleted)
        current[note.uri] = note
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertEquals(listOf(apk.uri, note.uri) + parts.map { it.uri }, deleted)
        assertEquals(extra, current[extra.uri])
        assertEquals(null, last.retryState)
    }

    @Test
    fun `旧版位图已删除根目录 即使重建同路径同快照也不能再删除子项`() {
        // 旧位图 0x2f：已核对 APK、两卷已处理、根目录已删、APK 已删。
        // 第 4 位子目录与第 6 位说明文件仍待重试，新建目录和文件复用了原来的文档 ID。
        val last = attempt(retryState = "Lw==")
        assertTrue(deleted.isEmpty())
        assertTrue(directories.isEmpty())
        assertEquals(note, current[note.uri])
        if (last is CleanupResult.Done) assertEquals(null, last.retryState)
        else assertEquals(CleanupResult.Keep, last)
    }

    @Test
    fun `根目录与所有输出已删 仍可单独重试先前删除失败的原卷`() {
        val first = attempt(denied = setOf(parts.last().uri)) as CleanupResult.Done
        assertTrue(first.rootRemoved)
        current[apk.uri] = apk
        current[note.uri] = note
        deleted.clear()
        directories.clear()
        val last = attempt(requireNotNull(first.retryState)) as CleanupResult.Done
        assertEquals(listOf(parts.last().uri), deleted)
        assertTrue(directories.isEmpty())
        assertEquals(null, last.retryState)
    }
}
