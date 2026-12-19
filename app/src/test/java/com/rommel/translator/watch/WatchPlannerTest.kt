package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveFormat
import org.junit.Assert.*
import org.junit.Test

class WatchPlannerTest {
    @Test
    fun `写入压缩包时仅跳过相同提供方的相同文件 停止后释放临时排除`() {
        val own = groups("own.zip").single()
        val other = groups("other.zip").single()
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            kotlinx.coroutines.runBlocking {
                ManualZipOutputs.writing("local", own.parts.single().id) {
                    assertTrue(ManualZipOutputs.contains("local", own))
                    assertFalse(ManualZipOutputs.contains("cloud", own))
                    assertFalse(ManualZipOutputs.contains("local", other))
                    throw kotlinx.coroutines.CancellationException("stop")
                }
            }
        }
        assertFalse(ManualZipOutputs.contains("local", own))
    }

    private fun file(name: String) = WatchFile("dir/$name", name, 100, 1234)
    private fun groups(vararg names: String) = WatchPlanner.groups(names.map(::file))

    @Test
    fun `常规包与需要内容探测的候选分开 过滤安装包和隐藏文件`() {
        val groups = groups(
            "a.zip", "b.rar", "c.7Z", "d.tar.gz", "movie.mp4", "cover.JPG", "封面.png",
            "说明.txt", "readme.pdf", "data.dat", "没有后缀", ".hidden.zip", "app.apk",
            "temp.zip.tmp", "report.docx", "file.xapk", "image.zip.aria2", "demo.2024"
        )
        assertEquals(setOf("a.zip", "b.rar", "c.7Z", "d.tar.gz"),
            groups.filter { it.format != ArchiveFormat.UNKNOWN }.map { it.name }.toSet())
        assertEquals(setOf("movie.mp4", "cover.JPG", "封面.png", "说明.txt", "readme.pdf", "data.dat", "没有后缀"),
            groups.filter { it.format == ArchiveFormat.UNKNOWN }.map { it.name }.toSet())
    }

    @Test
    fun `首卷带删和下载副本编号仍组成独立的有序分卷`() {
        val names = listOf("AZ.7z(1)(1).001删", "AZ.7z(1)(1).002", "AZ.7z(1)(1).003", "AZ.7z(1)(1).004")
        val group = WatchPlanner.groups(names.reversed().map(::file)).single()
        assertEquals("AZ.7z(1)(1)", group.name)
        assertEquals(ArchiveFormat.SEVEN_Z, group.format)
        assertEquals(names.map(::file), group.parts)
        assertEquals(2, WatchPlanner.groups((names + listOf("AZ.7z.001", "AZ.7z.002")).map(::file)).size)
    }

    @Test
    fun `分卷归组按格式排列 不能单独提交尾卷或仅有首卷的数字切片`() {
        fun parts(vararg names: String) = groups(*names).single().parts.map { it.name }
        assertEquals(listOf("x.z01", "x.z02", "x.zip"), parts("x.zip", "x.z02", "x.z01"))
        assertEquals(listOf("x.rar", "x.r00"), parts("x.r00", "x.rar"))
        assertEquals(listOf("x.part01.rar", "x.part02.rar"), parts("x.part02.rar", "x.part01.rar"))
        assertEquals(listOf("x.001", "x.002"), parts("x.002", "x.001"))
        for (name in listOf("x.z01", "x.r00", "x.7z.001", "x.part01.rar", "x.002")) {
            assertTrue(name, groups(name).isEmpty())
        }
    }

    @Test
    fun `缺卷重号和未写完的卷整组等待 其他包照常处理`() {
        val incomplete = listOf(
            file("a.7z.001"), file("a.7z.003"), file("b.7z.001"), file("b.7z.001删"), file("b.7z.002"),
            file("c.zip"), file("c.z02"), file("d.part1.rar"), file("d.part2.rar").copy(size = 0),
            file("e.7z.001"), file("e.7z.002"), file("e.7z.003").copy(size = -1),
            file("f.zip").copy(size = 0), file("g.jpg").copy(size = -1),
            file("h.zip"), file("h.zip").copy(id = "other"), file("ok.zip")
        )
        assertEquals("ok.zip", WatchPlanner.groups(incomplete).single().name)
    }

    @Test
    fun `存在下载器旁文件或下一卷正在写入时不开始`() {
        val candidates = groups(
            "a.zip", "a.zip.crdownload", "b.jpg", "b.JPG.PART", "c.rar", "c.r00.tmp",
            "d.7z.001", "d.7z.002", "d.7z.003.downloading", "e.zip", ".e.zip.aria2",
            "f.zip", "f.zip.td.cfg", "g.zip", "g.zip.quarkdownloading", "ok.rar"
        )
        assertEquals("ok.rar", candidates.single().name)
    }

    @Test
    fun `指纹与目录列举顺序无关 任意一卷的名称文档标识大小或时间变化都会更新`() {
        val a = file("a.7z.001")
        val b = file("a.7z.002").copy(size = 6L shl 30)
        fun hash(vararg files: WatchFile) = WatchPlanner.groups(files.toList()).single().fingerprint
        val original = hash(a, b)
        assertTrue(original.matches(Regex("[a-f0-9]{64}")))
        assertEquals(original, hash(b, a))
        assertEquals(original, WatchPlanner.fingerprint(listOf(b, a)))
        for (changed in listOf(b.copy(name = "a.7z.002删"), b.copy(id = "other"), b.copy(size = 2L shl 30),
            b.copy(modified = b.modified + (1L shl 32)))) {
            assertNotEquals(original, hash(a, changed))
        }
        assertNotEquals(original, hash(a, b, file("a.7z.003")))
    }

    @Test
    fun `首次启用跳过已有内容 新文件至少稳定三十秒 处理后不重复入队`() {
        val first = groups("old.zip", "photo.jpg")
        val initial = WatchPlanner.observe(null, first, 0)
        assertEquals(2, initial.size)
        assertTrue(initial.values.all { it.handled && !WatchPlanner.ready(it, 200_000) })
        val next = groups("old.zip", "new.rar", "photo.jpg")
        val id = next.single { it.name == "new.rar" }.fingerprint
        val before = WatchPlanner.observe(initial, next, 1000)
        val after = WatchPlanner.observe(before, next, 31_000)
        assertFalse(WatchPlanner.ready(after.getValue(id), 30_999))
        assertTrue(WatchPlanner.ready(after.getValue(id), 31_000))
        val done = after + (id to WatchMark(1000, true))
        val repeated = WatchPlanner.observe(done, next, 300_000)
        assertFalse(WatchPlanner.ready(repeated.getValue(id), 300_000))
        assertEquals(initial, WatchPlanner.observe(repeated, first, 301_000))
    }

    @Test
    fun `首轮空目录不漏新文件 大小变化或时间回拨都会重新计时`() {
        val old = groups("a.zip")
        val initial = WatchPlanner.observe(null, emptyList(), 0)
        val progress = WatchPlanner.observe(initial, old, 10_000)
        val updated = WatchPlanner.groups(listOf(file("a.zip").copy(size = 900)))
        val changed = WatchPlanner.observe(progress, updated, 37_000)
        assertEquals(WatchMark(37_000, false), changed.values.single())
        val reset = WatchPlanner.observe(changed, updated, 500)
        assertEquals(WatchMark(500, false), reset.values.single())
        assertFalse(WatchPlanner.ready(reset.values.single(), 30_000))
        assertTrue(WatchPlanner.ready(reset.values.single(), 30_500))
    }
}
