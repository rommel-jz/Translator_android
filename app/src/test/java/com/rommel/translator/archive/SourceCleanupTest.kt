package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SourceCleanupTest {
    @get:Rule val temp = TemporaryFolder()
    private val files = listOf("AZ.7z(1).001删", "AZ.7z(1).002", "AZ.7z(1).003").map {
        TrackedFile("tree/$it", it, 4096L, 17L)
    }
    private val originals = files.associateBy { it.uri }.toMutableMap()
    private val deleted = mutableListOf<String>()

    private fun runCleanup(
        enabled: Boolean = true,
        verified: Boolean = true,
        group: List<TrackedFile> = files,
        expected: Int = group.size,
        denied: String? = null,
        fails: String? = null
    ) = SourceCleanup.remove(
        group, expected, enabled, verified, originals::get,
        canDelete = { it != denied },
        delete = { it != fails && deleted.add(it) }
    )

    @Test
    fun `新开关关闭或输出没有完整写入时不会删除`() {
        runCleanup(enabled = false)
        runCleanup(verified = false)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `首页快捷删除只允许完整解压 已核对输出 且所有源卷可核对的任务`() {
        fun plan(group: List<TrackedFile> = files, complete: Boolean = true,
                 verified: Boolean = true, deleted: Int = 0) =
            SourceCleanup.quickDeletePlan(group, files.size, complete, verified, deleted)
        assertNull(plan(complete = false))
        assertNull(plan(verified = false))
        assertNull(plan(files.drop(1)))
        assertNull(plan(files.dropLast(1) + files.first()))
        assertNull(plan(files.dropLast(1) + files.last().copy(modified = 0L)))
        assertNull(plan(deleted = files.size))
        assertEquals(files.drop(1), requireNotNull(plan(deleted = 1)).sources)
    }

    @Test
    fun `首页确认前替换最后一卷时整组保留`() {
        val plan = requireNotNull(SourceCleanup.quickDeletePlan(files, files.size, true, true, 0))
        originals[files.last().uri] = files.last().copy(size = 1024L)
        val result = runCleanup(group = plan.sources)
        assertTrue(deleted.isEmpty())
        assertTrue(result.notice.contains("保留"))
    }

    @Test
    fun `首页删除中断后只允许重试尚未删除的原卷`() {
        val plan = requireNotNull(SourceCleanup.quickDeletePlan(files, files.size, true, true, 0))
        val first = runCleanup(group = plan.sources, fails = files[1].uri)
        val remaining = requireNotNull(plan.afterDeleting(first.deleted))
        assertEquals(files.drop(1), remaining.sources)
        val retry = runCleanup(group = remaining.sources)
        assertNull(remaining.afterDeleting(retry.deleted))
        assertEquals(files.map { it.uri }, deleted)
    }

    @Test
    fun `解压完成只清理输入清单 不依赖安装结果也不搜索同名前缀`() {
        originals["tree/AZ.7z(1).004"] = files.last().copy(uri = "tree/AZ.7z(1).004")
        originals["tree/out/test.apk"] = files.first().copy(uri = "tree/out/test.apk")
        val result = runCleanup()
        assertEquals(files.map { it.uri }, deleted)
        assertEquals(3, result.deleted)
        assertTrue(result.notice.contains("3"))
    }

    @Test
    fun `只有单个作为压缩包使用的媒体文件也能删除`() {
        val media = TrackedFile("tree/cover.jpg", "cover.jpg", 1024L, 99L)
        originals[media.uri] = media
        assertEquals(1, runCleanup(group = listOf(media)).deleted)
        assertEquals(listOf(media.uri), deleted)
    }

    @Test
    fun `缺少元数据 无删除权限 文件已变化时均保留全部源卷`() {
        runCleanup(group = files.dropLast(1), expected = 3)
        runCleanup(denied = files.last().uri)
        originals[files.last().uri] = files.last().copy(modified = 18L)
        runCleanup()
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `中途失败要报告真实数量并停止继续删除`() {
        val result = runCleanup(fails = files[1].uri)
        assertEquals(listOf(files.first().uri), deleted)
        assertEquals(1, result.deleted)
        assertTrue(result.notice.contains("2"))
    }

    @Test
    fun `两个开关同时打开时安装清单不再跟踪源卷`() {
        assertTrue(SourceCleanup.sourcesForInstall(files, deleteAfterExtract = true).isEmpty())
        assertEquals(files, SourceCleanup.sourcesForInstall(files, deleteAfterExtract = false))
    }

    @Test
    fun `真实 ZIP 分卷解压后删除原卷 安装确认只清理本次输出`() {
        fun snapshot(path: String): TrackedFile? {
            val f = File(path)
            return if (f.isFile) TrackedFile(path, f.name, f.length(), f.lastModified()) else null
        }
        val zip = temp.newFile("source.zip")
        ArchiveFixtures.writeZip(zip, mapOf("app.apk" to "sample".toByteArray(), "readme.txt" to "hi".toByteArray()))
        val dir = temp.newFolder("downloads")
        val parts = ArchiveFixtures.splitToNumberedVolumes(zip, File(dir, "AZ.zip").path, 128)
        assertTrue(parts.size > 1)
        val first = File(dir, "AZ.zip.001删")
        assertTrue(parts.first().renameTo(first))
        val group = VolumeResolver.groupNames(dir.list()!!.toList()).single()
        val volumes = group.names.map { File(dir, it) }
        val before = volumes.map { requireNotNull(snapshot(it.path)) }
        val prepared = ArchivePreparer.prepareStreams(
            volumes.map { f -> { f.inputStream() } }, volumes.map(File::length), group.format,
            group.displayName, temp.newFolder()
        ) {}
        val out = File(dir, "AZ_extracted")
        ArchiveExtractor.extract(prepared.file, prepared.format, group.displayName, null, out, emptyList()) { _, _ -> }
        val apk = File(out, "app.apk")
        val note = File(out, "readme.txt")
        val outputs = listOf(apk, note).map { requireNotNull(snapshot(it.path)) }
        val cleaned = SourceCleanup.remove(before, volumes.size, true, true, ::snapshot, { true }) { File(it).delete() }
        assertEquals(volumes.size, cleaned.deleted)
        assertTrue(volumes.none { it.exists() })
        assertEquals("sample", apk.readText())
        assertEquals("hi", note.readText())

        first.writeText("后来下载的另一个包")
        val extra = File(out, "new.txt").apply { writeText("后来加入的文件") }
        val plan = InstallCleanupPlan(listOf(outputs.first()), listOf(out.path),
            SourceCleanup.sourcesForInstall(before, true), 0)
        val result = plan.afterInstall(
            apk.path, true, true, emptySet(), ::snapshot, outputs::forEach,
            deleteFile = { File(it).delete() }, deleteIfEmpty = { File(it).delete() },
            beginCleanup = { true },
            rootMatches = { _, _ -> true },
            hasDescendant = { root, item -> File(item).canonicalFile.startsWith(File(root).canonicalFile) }
        ) as CleanupResult.Done
        assertEquals(2, result.deleted)
        assertTrue(!apk.exists() && !note.exists())
        assertEquals("后来下载的另一个包", first.readText())
        assertEquals("后来加入的文件", extra.readText())
    }
}
