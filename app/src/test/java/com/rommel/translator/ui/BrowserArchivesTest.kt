package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BrowserArchivesTest {
    private fun item(name: String, id: String = name, size: Long = 0, time: Long = 0, folder: Boolean = false) =
        FileEntry(id, name, "", size, folder, time)

    private val folder = item("Folder", folder = true)
    private val first = item("AZ.7z(1)(1).001删")
    private val second = item("AZ.7z(1)(1).002")
    private val third = item("AZ.7z(1)(1).003")

    @Test
    fun `文件夹始终排在前面 时间和大小降序 相等时按名称和 ID 排列`() {
        val older = item("B.zip", size = 20, time = 10)
        val newest = item("c.7z", size = 5, time = 70)
        val unknown = item("a.rar", size = 20)
        val duplicate = older.copy(docId = "1")
        val entries = listOf(older, unknown, newest, folder, duplicate)
        assertEquals(listOf(folder, unknown, duplicate, older, newest), entries.sortedWith(BrowserSort.NAME.order))
        assertEquals(listOf(folder, newest, duplicate, older, unknown), entries.sortedWith(BrowserSort.TIME.order))
        assertEquals(listOf(folder, unknown, duplicate, older, newest), entries.sortedWith(BrowserSort.SIZE.order))
    }

    @Test
    fun `搜索不区分大小写 全选只操作匹配的项目`() {
        val entries = listOf(folder, first, second, third)
        assertSame(entries, filterFiles(entries, " "))
        val matches = filterFiles(entries, " az.7Z ")
        assertEquals(listOf(first, second, third), matches)
        assertEquals(matches, FileSelection().toggleAll(matches).items(entries))
        assertTrue(filterFiles(entries, "not found").isEmpty())
    }

    @Test
    fun `搜索只看到中间卷也会从目录补齐首尾卷`() = runBlocking {
        val all = listOf(third, first, second, item("AZ.7z.001"), folder)
        val selected = filterFiles(all, "002")
        val plan = planExtraction(all, selected) { error("无需内容探测") }
        assertEquals("AZ.7z(1)(1)", plan.targets.single().name)
        assertEquals(ArchiveFormat.SEVEN_Z, plan.targets.single().format)
        assertEquals(listOf(first, second, third), plan.targets.single().parts)
        assertEquals(0, plan.skipped)
    }

    @Test
    fun `多选相同组的不同卷只提取一次 不合并同名下载副本`() = runBlocking {
        val copied = item("AZ.7z.001")
        val all = listOf(second, copied, third, first)
        val plan = planExtraction(all, all) { error("无需内容探测") }
        assertEquals(listOf(listOf(first, second, third), listOf(copied)), plan.targets.map { it.parts })
        assertEquals(0, plan.skipped)
    }

    @Test
    fun `只识别选中的伪装候选 普通图片 文本 安装包和文件夹不进队列`() = runBlocking {
        val cover = item("海报.jpg")
        val pdf = item("档案.pdf")
        val text = item("说明.txt")
        val selected = listOf(cover, folder, pdf, text, item("app.apk"), item("ok.zip"))
        val probes = mutableListOf<FileEntry>()
        val plan = planExtraction(selected + item("其他.png"), selected) {
            probes += it
            if (it == pdf) ArchiveFormat.RAR else null
        }
        assertEquals(listOf(cover, pdf, text), probes)
        assertEquals(listOf("档案.pdf", "ok.zip"), plan.targets.map { it.name })
        assertEquals(ArchiveFormat.RAR, plan.targets.first().format)
        assertEquals(4, plan.skipped)
    }

    @Test
    fun `缺卷和重号只跳过有问题的压缩包并提示原因`() = runBlocking {
        val valid = item("ok.zip")
        val entries = listOf(first, third, valid, item("data.zip.001"), item("data.zip.001删"))
        val plan = planExtraction(entries, entries) { error("无需内容探测") }
        assertEquals(listOf(valid), plan.targets.single().parts)
        assertEquals(4, plan.skipped)
        assertTrue(plan.firstIssue.orEmpty().contains(".002"))
    }

    @Test
    fun `同名文件只处理选择的文档 ID`() = runBlocking {
        val a = item("cover.jpg", id = "A")
        val b = item("cover.jpg", id = "B")
        val plan = planExtraction(listOf(a, b), listOf(b)) { ArchiveFormat.ZIP }
        assertEquals(listOf(b), plan.targets.single().parts)
    }

    @Test
    fun `单个数字后缀需要检查内容 避免误解压带年份的文件`() = runBlocking {
        val report = item("报告.2024")
        val unknown = item("压缩包.001")
        val entries = listOf(report, unknown)
        val plan = planExtraction(entries, entries) { if (it == unknown) ArchiveFormat.ZIP else null }
        assertEquals(listOf(unknown), plan.targets.single().parts)
        assertEquals(ArchiveFormat.ZIP, plan.targets.single().format)
        assertEquals(1, plan.skipped)
    }

    @Test(expected = CancellationException::class)
    fun `停止检查时不继续探测或返回半份队列`() {
        runBlocking {
            val files = listOf(item("first.zip"), item("a.png"), item("b.bin"))
            planExtraction(files, files) { throw CancellationException() }
        }
    }
}
