package com.rommel.translator.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FileBatchTest {
    private val first = FileEntry("1", "readme.txt", "text/plain", 10, false)
    private val second = first.copy(docId = "2")
    private val folder = FileEntry("3", "Notes", "", 0, true)
    private val all = listOf(folder, first, second)

    @Test
    fun `同名文件按文档 ID 独立勾选并且只操作仍存在的文件`() {
        val selected = FileSelection().toggle("2").toggle("1").toggle("1")
        assertEquals(listOf(second), selected.items(all))
        assertTrue(selected.items(listOf(first)).isEmpty())
    }

    @Test
    fun `部分选择后全选包括文件夹且再次点击清空`() {
        val selected = FileSelection().toggle("2").toggleAll(all)
        assertEquals(all, selected.items(all))
        assertTrue(selected.toggleAll(all).items(all).isEmpty())
    }

    @Test
    fun `混合文件分享不限类型且不会静默跳过文件夹`() {
        assertEquals("text/plain", shareMime(listOf(first, second)))
        assertEquals("*/*", shareMime(listOf(first, second.copy(mime = "image/png"))))
        assertNull(shareMime(all))
        assertNull(shareMime(emptyList()))
    }

    @Test
    fun `禁止把目录粘贴进自己或后代但允许复制到同级目录`() {
        assertFalse(canPaste(all, listOf("root", "3")))
        assertFalse(canPaste(all, listOf("root", "3", "child")))
        assertTrue(canPaste(all, listOf("root", "30")))
    }

    @Test
    fun `某一项失败仍处理后续项并保留失败原因`() = runBlocking {
        val processed = mutableListOf<String>()
        val batch = FileBatch(all)
        batch.process { item ->
            if (item == first) throw IOException("只读")
            processed.add(item.docId)
        }
        assertEquals(listOf("3", "2"), processed)
        assertEquals(listOf(first), batch.remaining(all))
        assertTrue(batch.firstError.orEmpty().contains("只读"))
        assertTrue(batch.firstError.orEmpty().contains("readme.txt"))
    }

    @Test
    fun `批量确认后同路径文件被新下载替换 保留新文件并继续删除其他项`() = runBlocking {
        val middle = second.copy(name = "download.zip", modified = 12)
        val replacement = middle.copy(size = 900, modified = 50)
        val last = first.copy(docId = "3", name = "notes.txt")
        val selected = listOf(first, middle, last)
        val documents = selected.associateBy { it.docId }.toMutableMap()
        val batch = FileBatch(selected)
        batch.process { entry ->
            val current = entry.requireCurrent(documents[entry.docId])
            documents.remove(current.docId)
            if (entry == first) documents[middle.docId] = replacement
        }
        assertEquals(listOf(replacement), documents.values.toList())
        assertEquals(2, batch.completedCount)
        assertEquals(listOf(middle), batch.remaining(selected))
        assertTrue(batch.firstError.orEmpty().contains("download.zip"))
        assertTrue(batch.firstError.orEmpty().contains("变化"))
    }

    @Test
    fun `重命名和删除前拒绝同大小新版本 同名异物 文件变目录及无法读取的目标`() {
        val old = first.copy(modified = 10)
        for (replacement in listOf(
            old.copy(modified = 11), old.copy(size = 11), old.copy(docId = "new"),
            old.copy(name = "new.txt"), old.copy(mime = "application/zip"),
            old.copy(isDir = true), null
        )) {
            val error = assertThrows(IllegalStateException::class.java) { old.requireCurrent(replacement) }
            assertTrue(error.message.orEmpty().contains("刷新"))
        }
        assertThrows(IllegalStateException::class.java) { folder.requireCurrent(folder.copy(modified = 5)) }
        assertEquals(old, old.requireCurrent(old.copy()))
        assertEquals(folder, folder.requireCurrent(folder.copy()))
    }

    @Test
    fun `目录大小和存储服务未提供的可选信息不会阻止操作`() {
        val directory = folder.copy(size = 4096)
        assertEquals(directory, folder.requireCurrent(directory))
        val displayed = first.copy(size = 0, modified = 0)
        val unknown = displayed.copy(size = -1)
        assertEquals(unknown, displayed.requireCurrent(unknown))
        assertThrows(IllegalStateException::class.java) { displayed.requireCurrent(first) }
    }

    @Test(expected = CancellationException::class)
    fun `取消时停止批次而不继续删除`() {
        runBlocking {
            FileBatch(all).process { throw CancellationException() }
        }
    }

    @Test
    fun `中途停止后重试只处理未完成的文件`() = runBlocking {
        val batch = FileBatch(all)
        val attempted = mutableListOf<String>()
        try {
            batch.process { item ->
                attempted.add(item.docId)
                if (item == first) throw CancellationException()
            }
        } catch (_: CancellationException) {
            // 与用户点停止后更新剪贴板的时机一致。
        }
        assertEquals(listOf("3", "1"), attempted)
        assertEquals(listOf(first, second), batch.remaining(all))
    }
}
