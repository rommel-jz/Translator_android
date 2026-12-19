package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test

class ConvenienceTest {
    @Test
    fun `每个请求只前进一步 失败不影响后续任务`() {
        val progress = BatchProgress().advance("a.zip", null)
            .advance("b.7z", "需要密码").advance("c.rar", null)
        assertEquals(3, progress.completed)
        assertEquals(2, progress.succeeded)
        assertTrue(progress.summary(3).contains("成功 2"))
        assertTrue(progress.summary(3).contains("b.7z"))
        assertTrue(progress.summary(3).contains("需要密码"))
        assertTrue(progress.summary(5).contains("未处理 2"))
    }

    @Test
    fun `长队列限制失败详情长度 仍保留准确总数`() {
        var batch = BatchProgress()
        repeat(2000) { batch = batch.advance("a".repeat(400), "error".repeat(400)) }
        assertEquals(2000, batch.failed)
        assertTrue(batch.summary(2000).length < 1000)
    }

    @Test
    fun `仅主动发起且完整解出唯一安装包时自动弹出确认`() {
        val ok = BatchProgress().advance("a.zip", null)
        assertTrue(ok.shouldOfferInstall(true, 1))
        assertFalse(ok.shouldOfferInstall(false, 1))
        assertFalse(ok.shouldOfferInstall(true, 0))
        assertFalse(ok.shouldOfferInstall(true, 2))
        assertFalse(ok.advance("b.zip", "失败").shouldOfferInstall(true, 1))
        assertFalse(ok.advance("b.zip", null, partial = true).shouldOfferInstall(true, 1))
    }

    @Test
    fun `空间估算考虑缓存释放时机及不同存储卷`() {
        val gib = 1024L * 1024 * 1024
        // 当前压缩包已缓存。解压到同一卷还要容纳结果和写入的副本，但缓存会先释放。
        assertEquals(5 * gib, StorageCheck.remainingNeeded(gib, 3 * gib, true))
        assertEquals(3 * gib, StorageCheck.remainingNeeded(4 * gib, 3 * gib, true))
        assertEquals(3 * gib, StorageCheck.remainingNeeded(gib, 3 * gib, false))
        assertEquals(Long.MAX_VALUE, StorageCheck.remainingNeeded(0, Long.MAX_VALUE, true))
        assertNull(StorageCheck.problem(0, 0, "缓存"))
        assertNull(StorageCheck.problem(3 * gib, 3 * gib, "缓存"))
        val issue = StorageCheck.problem(3 * gib, gib, "缓存").orEmpty()
        assertTrue(issue.contains("空间不足") && issue.contains("还差"))
    }

    @Test
    fun `先清理最后一组也保留其他同名安装包且不再次自动弹窗`() {
        fun apk(root: String) = ExtractedApk("$root/game.apk", "game.apk", 100L, 42L, "game.zip", root)
        val first = apk("a")
        val second = apk("b")
        val batch = ExtractState(done = true, batchTotal = 2, batchSummary = "成功 2",
            apks = listOf(first, second), apkCount = 2)
        val next = batch.afterOutputCleanup("b")
        assertEquals(listOf(first), next.apks)
        assertEquals(1, next.apkCount)
        assertEquals("成功 2", next.batchSummary)
        assertFalse(next.autoInstallPending)
        assertEquals(next, next.afterOutputCleanup("b"))
        assertEquals(0, next.afterOutputCleanup("a").apkCount)
        val running = batch.copy(running = true)
        assertSame(running, running.afterOutputCleanup("a"))
    }

    @Test
    fun `空间预检查读取实际 ZIP 内容大小 不创建解压文件`() {
        val dir = java.nio.file.Files.createTempDirectory("zip-size").toFile()
        try {
            val zip = dir.resolve("test.zip")
            ArchiveFixtures.writeZip(zip, mapOf("a" to ByteArray(1000), "b" to ByteArray(7500)))
            val prepared = ArchivePreparer.Prepared(zip, ArchiveFormat.ZIP)
            assertEquals(8500L, StorageCheck.estimate(prepared, zip.name, null))
            assertEquals(listOf(zip), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }
}
