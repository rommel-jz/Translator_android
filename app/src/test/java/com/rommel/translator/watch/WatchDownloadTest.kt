package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFixtures
import com.rommel.translator.archive.ArchivePreparer
import com.rommel.translator.archive.BatchProgress
import com.rommel.translator.archive.MediaArchiveDetector
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchDownloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `首次预检同组未完成优先于坏快照 无标记时替换或快照缺失仍失败`() {
        val zip = WatchFile("id", "game.zip", 128, 20)
        val id = WatchPlanner.fingerprint(listOf(zip))
        val marker = WatchFile("tmp", ".game.zip.aria2", 32, 40)
        fun verify(sources: List<WatchFile>, files: List<WatchFile>, wait: Boolean = true) {
            WatchPlanner.verifyQueued(zip.name, sources, 1, id, allowWaiting = wait) { key ->
                assertEquals(WatchPlanner.groupKey(zip.name), key)
                files.filter { WatchPlanner.groupKey(it.name) == key }
            }
        }
        val zero = zip.copy(size = 0)
        val changed = zip.copy(modified = 50)
        assertThrows(WatchDownloadPending::class.java) { verify(emptyList(), listOf(zero)) }
        assertThrows(WatchDownloadPending::class.java) { verify(listOf(zero), listOf(zero)) }
        assertThrows(WatchDownloadPending::class.java) { verify(listOf(changed), listOf(changed, marker)) }
        fun reject(sources: List<WatchFile>, files: List<WatchFile>, wait: Boolean = true) {
            val error = assertThrows(IllegalStateException::class.java) { verify(sources, files, wait) }
            assertFalse(error is WatchDownloadPending)
        }
        reject(emptyList(), listOf(zip))
        reject(listOf(changed), listOf(zip))
        reject(listOf(changed), listOf(changed, marker.copy(name = "other.zip.part")))
        reject(listOf(zero), listOf(zero, marker), wait = false)
    }

    @Test fun `分卷显示名缺少数字后缀 依照仍能核实的原卷在同一组内检查`() {
        val first = WatchFile("first", "game.7z.001", 64, 10)
        val last = WatchFile("last", "game.7z.002", 32, 20)
        val group = WatchPlanner.groups(listOf(first, last)).single()
        assertEquals("game.7z", group.name)
        assertThrows(WatchDownloadPending::class.java) {
            WatchPlanner.verifyQueued(group.name, listOf(last), 2, group.fingerprint, allowWaiting = true) { key ->
                assertEquals(WatchPlanner.groupKey(first.name), key)
                listOf(first.copy(size = 0), last)
            }
        }
    }

    @Test fun `恢复等待时清除已进历史的旧指纹 重复恢复从再次看到完整文件起计时`() {
        val file = temp.root.resolve("history")
        val groups = WatchPlanner.groups(listOf(WatchFile("id", "b.zip", 10, 20)))
        val id = groups.single().fingerprint
        val ledger = WatchLedger(file)
        ledger.observe(emptyList(), 0)
        ledger.observe(groups, 1000)
        ledger.markHandled(listOf(id))
        assertTrue(ledger.observe(emptyList(), 50_000).isEmpty())
        repeat(2) { WatchLedger(file).recordQueue(listOf(id), BatchProgress().waitForDownload()) }
        val mark = WatchLedger(file).observe(groups, 100_000).getValue(id)
        assertEquals(WatchMark(100_000, false), mark)
        assertFalse(WatchPlanner.ready(mark, 129_999))
        assertTrue(WatchPlanner.ready(mark, 130_000))
    }

    @Test fun `排队后出现下载标记 重启后同一指纹移除标记并重新稳定只提交一次`() {
        val file = temp.root.resolve("history")
        val a = WatchFile("id-a", "a.zip", 64, 10)
        val b = WatchFile("id-b", "b.zip", 128, 20)
        val groups = WatchPlanner.groups(listOf(a, b)).sortedBy { it.name }
        val ids = groups.map { it.fingerprint }
        val ledger = WatchLedger(file)
        ledger.observe(emptyList(), 0)
        ledger.observe(groups, 1000)
        assertTrue(ledger.observe(groups, 31_000).values.all { WatchPlanner.ready(it, 31_000) })
        ledger.recordQueue(ids, BatchProgress())
        val marker = WatchFile("id-tmp", ".b.zip.aria2", 30, 40)
        assertThrows(WatchDownloadPending::class.java) {
            WatchPlanner.verifyQueued(b.name, listOf(b), 1, ids[1], allowWaiting = true) { listOf(b, marker) }
        }
        // 第一个包已完成，第二个包没写出任何内容。模拟写完队列游标后进程中断。
        val progress = BatchProgress().advance(a.name, null).waitForDownload()
        val restored = BatchProgress(completed = progress.completed, retryState = progress.retryState)
        WatchLedger(file).recordQueue(ids, restored)
        val resumed = WatchLedger(file)
        assertTrue(resumed.observe(WatchPlanner.groups(listOf(a, b, marker)), 90_000).values.single().handled)
        fun ready(time: Long) = WatchLedger(file).observe(groups, time)
            .filterValues { WatchPlanner.ready(it, time) }.keys
        assertTrue(ready(100_000).isEmpty())
        assertTrue(ready(129_999).isEmpty())
        assertEquals(setOf(ids[1]), ready(130_000))
        WatchPlanner.verifyQueued(b.name, listOf(b), 1, ids[1], allowWaiting = true) { listOf(b) }
        resumed.recordQueue(listOf(ids[1]), BatchProgress())
        assertTrue(ready(200_000).isEmpty())
    }

    @Test fun `仅写出之前明确未写完的文件可恢复等待 取消普通失败和已输出不自动重跑`() {
        val files = listOf("failed", "cancelled", "written").map { WatchFile(it, "$it.zip", 120, 80) }
        val ids = files.map { WatchPlanner.fingerprint(listOf(it)) }
        val partial = listOf(files.last().copy(size = 0)) // SAF 的 FLAG_PARTIAL
        assertThrows(WatchDownloadPending::class.java) {
            WatchPlanner.verifyQueued(files.last().name, listOf(files.last()), 1, ids.last(), true) { partial }
        }
        fun rejected(current: List<WatchFile>, beforeWriting: Boolean) {
            val error = assertThrows(IllegalStateException::class.java) {
                WatchPlanner.verifyQueued(files.last().name, listOf(files.last()), 1, ids.last(), beforeWriting) { current }
            }
            assertFalse(error is WatchDownloadPending)
        }
        rejected(partial, false)
        rejected(listOf(files.last().copy(size = 200)), true)
        rejected(emptyList(), true)
        val ledger = WatchLedger(temp.root.resolve("history"))
        ledger.observe(emptyList(), 0)
        val groups = WatchPlanner.groups(files)
        ledger.observe(groups, 1000)
        ledger.recordQueue(ids, BatchProgress())
        val progress = BatchProgress().advance("failed.zip", "解压错误").skip().advance("written.zip", null)
        ledger.recordQueue(ids, progress)
        ledger.observe(emptyList(), 40_000)
        assertTrue(ledger.observe(groups, 80_000).values.all { it.handled })
        assertEquals(listOf(0), progress.retryItems { index, _ -> index })
    }

    @Test fun `排队后出现尾卷或临时文件会拦截旧任务且同名前缀互不影响`() {
        fun part(name: String) = WatchFile(name, name, 123, 500)
        val items = listOf(part("AZ.7z.001删"), part("AZ.7z.002"))
        val queued = WatchPlanner.groups(items).single()
        val key = WatchPlanner.groupKey(items.first().name)
        fun unchanged(extra: WatchFile): Boolean {
            val current = (items + extra).filter { WatchPlanner.groupKey(it.name) == key }
            return WatchPlanner.groups(current).singleOrNull()?.fingerprint == queued.fingerprint
        }
        assertTrue(unchanged(part("AZ.7z(1).003.tmp")))
        assertFalse(unchanged(part("AZ.7z.003")))
        assertFalse(unchanged(part(".AZ.7z.003.aria2")))
        assertFalse(unchanged(part("AZ.7z.002.partial")))
        assertFalse(unchanged(part("AZ.7z.003").copy(size = 0)))
    }

    @Test fun `视频追加压缩包后等到稳定才提取 安装包只交付一次`() {
        val video = temp.newFile("game.mp4")
        ArchiveFixtures.copyResource("samples/media/cover.mp4", video)
        val original = video.readBytes()
        val history = WatchLedger(temp.root.resolve("history"))
        fun ready(time: Long): List<WatchGroup> {
            val file = WatchFile("download/game.mp4", video.name, video.length(), video.lastModified())
            val groups = WatchPlanner.groups(listOf(file))
            val marks = history.observe(groups, time)
            return groups.filter { WatchPlanner.ready(marks.getValue(it.fingerprint), time) }
        }
        assertTrue(ready(0).isEmpty())
        video.appendBytes(byteArrayOf(0x50, 0x4b))
        assertTrue(ready(1_000).isEmpty())
        val bytes = "fixture".toByteArray()
        ArchiveFixtures.writePrefixedZip(video, original, mapOf("game.apk" to bytes))
        assertTrue(ready(10_000).isEmpty())
        assertTrue(ready(39_999).isEmpty())
        val group = ready(40_000).single()
        val match = video.inputStream().use { MediaArchiveDetector.detect(it.channel, group.name) }!!
        val prepared = ArchivePreparer.prepareStreams(
            listOf({ video.inputStream() }), listOf(video.length()), match.format, group.name, temp.newFolder()
        ) {}
        val output = temp.newFolder()
        assertTrue(ArchiveExtractor.extract(prepared.file, prepared.format, group.name, null, output, emptyList()) { _, _ -> })
        assertArrayEquals(bytes, output.resolve("game.apk").readBytes())
        history.markHandled(listOf(group.fingerprint))
        assertTrue(ready(200_000).isEmpty())
    }
}
