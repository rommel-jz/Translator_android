package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFixtures
import com.rommel.translator.archive.ArchivePreparer
import com.rommel.translator.archive.MediaArchiveDetector
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchDownloadTest {
    @get:Rule val temp = TemporaryFolder()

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
