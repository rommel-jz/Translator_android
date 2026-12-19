package com.rommel.translator.watch

import kotlinx.coroutines.runBlocking
import com.rommel.translator.archive.VolumeResolver
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchTreeTest {
    @get:Rule val temp = TemporaryFolder()

    private fun directory(
        files: Map<String, List<String>>,
        children: Map<String, List<String>>,
        recursive: Boolean = true,
        excluded: Set<String> = emptySet(),
        visited: MutableList<String> = mutableListOf()
    ): WatchScan = runBlocking {
        WatchPlanner.scan("root", recursive, excluded) { parent, _, add ->
            visited += parent
            children[parent].orEmpty().forEach { add(it, it) }
            files[parent].orEmpty().map { WatchFile("$parent/$it", it, 100, 200) }
        }
    }

    @Test fun `未启用时只读取根目录 启用时限制深度并跳过输出目录和隐藏目录`() {
        val children = mapOf(
            "root" to listOf("夸克", "AZ_extracted", "AZ_extracted (2)", ".cache", "曾经发布的目录"),
            "夸克" to listOf("aa"), "aa" to listOf("bb"), "bb" to listOf("cc")
        )
        val visited = mutableListOf<String>()
        directory(emptyMap(), children, recursive = false, visited = visited)
        assertEquals(listOf("root"), visited)
        visited.clear()
        directory(emptyMap(), children, excluded = setOf("曾经发布的目录"), visited = visited)
        assertEquals(listOf("root", "夸克", "aa", "bb"), visited)
    }

    @Test fun `目录重复和循环引用只访问一次 单独授权的子目录由自身处理`() {
        val children = mapOf("root" to listOf("a", "b", "c"), "a" to listOf("root", "b", "c"))
        val visited = mutableListOf<String>()
        directory(emptyMap(), children, excluded = setOf("b"), visited = visited)
        assertEquals(listOf("root", "a", "c"), visited)
    }

    @Test fun `同名分卷不能跨文件夹拼接 补齐后分别绑定真实父目录`() {
        val children = mapOf("root" to listOf("a", "b"))
        val first = "AZ.7z(1)(1).001删"
        val second = "AZ.7z(1)(1).002"
        val split = directory(mapOf("a" to listOf(first), "b" to listOf(second)), children)
        assertTrue(split.groups.isEmpty())
        assertTrue(split.waiting.orEmpty().contains("分卷"))
        val complete = directory(mapOf("a" to listOf(first, second), "b" to listOf(first, second)), children)
        assertNull(complete.waiting)
        assertEquals(listOf("a", "b"), complete.groups.map { it.parentDocId })
        assertEquals(2, complete.groups.distinctBy { it.fingerprint }.size)
        complete.groups.forEach { group ->
            assertTrue(group.parts.all { it.id.startsWith(group.parentDocId + "/") })
        }
    }

    @Test fun `首次登记跳过旧子目录内容 新建子目录首批下载会等待三十秒`() {
        val ledger = WatchLedger(temp.root.resolve("watch"))
        val old = directory(mapOf("a" to listOf("one.zip")), mapOf("root" to listOf("a")))
        val first = ledger.observe(old.groups, 500)
        assertTrue(first.values.single().handled)
        val next = directory(mapOf("a" to listOf("one.zip"), "b" to listOf("one.zip")), mapOf("root" to listOf("a", "b")))
        val newId = next.groups.single { it.parentDocId == "b" }.fingerprint
        val marks = ledger.observe(next.groups, 1000)
        assertEquals(WatchMark(1000, false), marks.getValue(newId))
        assertTrue(WatchPlanner.ready(ledger.observe(next.groups, 31000).getValue(newId), 31000))
    }

    @Test fun `缺卷显示卷号 后续卷未写完时继续等待 完整后恢复`() {
        fun scan(vararg names: String) = directory(mapOf("root" to names.toList()), emptyMap())
        val old = scan("game.7z.001", "game.7z.003", "unrelated.zip")
        assertTrue(old.waiting.orEmpty().contains(".002"))
        assertEquals("unrelated.zip", old.groups.single().name)
        val partial = scan("game.7z.001", "game.7z.002.tmp", "game.7z.003")
        assertTrue(partial.groups.isEmpty())
        assertTrue(partial.waiting.orEmpty().contains("下载"))
        val ready = scan("game.7z.001", "game.7z.002", "game.7z.003")
        assertNull(ready.waiting)
        assertEquals(3, ready.groups.single().parts.size)
        val ledger = WatchLedger(temp.root.resolve("completion"))
        ledger.observe(old.groups, 0)
        ledger.observe(partial.groups, 10_000)
        val pending = ledger.observe(ready.groups, 20_000).values.single()
        assertFalse(WatchPlanner.ready(pending, 49_999))
        assertTrue(WatchPlanner.ready(pending, 50_000))
        assertNull(scan("report.2024", "doc.docx").waiting)
    }

    @Test fun `整棵树合计超限时中止扫描而不把半份结果写为基线`() {
        val tooMany = List(WatchPlanner.MAX_DIRECTORIES) { "dir$it" }
        assertThrows(WatchLimitExceeded::class.java) { directory(emptyMap(), mapOf("root" to tooMany)) }
        assertThrows(WatchLimitExceeded::class.java) {
            directory(
                mapOf("root" to List(6_000) { "$it.docx" }, "nested" to List(6_001) { "$it.docx" }),
                mapOf("root" to listOf("nested"))
            )
        }
    }

    @Test fun `扩展范围不误解压子目录的旧包 也不丢弃原目录等待中的任务`() {
        val ledger = WatchLedger(temp.root.resolve("scope"))
        ledger.observe(emptyList(), 0)
        val direct = directory(mapOf("root" to listOf("current.zip")), emptyMap()).groups
        val pending = ledger.observe(direct, 100)
        val nested = directory(
            mapOf("root" to listOf("current.zip"), "child" to listOf("old.zip")),
            mapOf("root" to listOf("child"))
        ).groups
        val extended = ledger.observe(nested, 500, "recursive")
        assertEquals(pending.values.single(), extended[direct.single().fingerprint])
        assertTrue(extended.getValue(nested.last().fingerprint).handled)
        ledger.markHandled(listOf(direct.single().fingerprint))
        val added = WatchPlanner.groups(listOf(WatchFile("child/new.zip", "new.zip", 100, 5)))
        val next = ledger.observe(nested + added, 1000, "recursive")
        assertFalse(next.getValue(added.single().fingerprint).handled)
    }

    @Test fun `升级旧监听清单后仍能继续原有等待与历史去重`() {
        val file = temp.root.resolve("v2")
        val groups = directory(mapOf("root" to listOf("a.zip", "b.zip", "c.zip")), emptyMap()).groups
        java.io.DataOutputStream(file.outputStream()).use {
            it.writeInt(2)
            it.writeInt(1)
            it.writeUTF(groups[0].fingerprint)
            it.writeLong(100)
            it.writeBoolean(false)
            it.writeInt(1)
            it.writeUTF(groups[1].fingerprint)
        }
        val marks = WatchLedger(file).observe(groups, 500)
        assertEquals(WatchMark(100, false), marks.getValue(groups[0].fingerprint))
        assertTrue(marks.getValue(groups[1].fingerprint).handled)
        assertEquals(WatchMark(500, false), marks.getValue(groups[2].fingerprint))
        assertEquals(marks, WatchLedger(file).read())
    }

    @Test fun `手动重试可补入同目录新卷 按卷号排序`() {
        val a = WatchFile("id-a", "AZ.7z(1)(1).001删", 100, 1)
        val b = WatchFile("id-b", "AZ.7z(1)(1).002", 95, 2)
        assertEquals(listOf("id-a", "id-b"), WatchPlanner.retryVolumeIds(listOf("id-a"), listOf(b, a)))
        assertEquals(listOf("id-a"), WatchPlanner.retryVolumeIds(listOf("id-a"), listOf(a)))
    }

    @Test fun `用原始卷名查分组 末尾 zip 可补排至前面的卷`() {
        assertEquals(WatchPlanner.groupKey("game.7z.002"), VolumeResolver.retryVolumeKey("game.7z.001删"))
        assertEquals(WatchPlanner.groupKey("game.part02.rar"), VolumeResolver.retryVolumeKey("game.part01.rar"))
        assertEquals(WatchPlanner.groupKey("game.r00"), VolumeResolver.retryVolumeKey("game.rar"))
        assertNull(VolumeResolver.retryVolumeKey("game.7z"))
        assertNull(VolumeResolver.retryVolumeKey("game.jpg"))
        val main = WatchFile("tail", "game.zip", 60, 1)
        val first = WatchFile("first", "game.z01", 90, 2)
        assertEquals(WatchPlanner.groupKey(first.name), VolumeResolver.retryVolumeKey(main.name))
        assertEquals(listOf("first", "tail"), WatchPlanner.retryVolumeIds(listOf("tail"), listOf(main, first)))
    }

    @Test fun `手动重试不能替换旧卷 混入重复卷或未下完的卷`() {
        val a = WatchFile("original", "a.7z.001", 100, 1)
        val b = WatchFile("other", "a.7z.002", 50, 2)
        fun reject(vararg parts: WatchFile) {
            assertThrows(IllegalStateException::class.java) {
                WatchPlanner.retryVolumeIds(listOf(a.id), parts.toList())
            }
        }
        reject(a.copy(id = "new-id"), b)
        reject(a, b.copy(name = "a.7z.001删"))
        reject(a, b.copy(name = "a.7z.002.tmp"))
        reject(a, b.copy(name = "a.7z.003"))
        reject(a, b.copy(size = 0))
        reject(a, b.copy(name = "unrelated.zip"))
    }
}
