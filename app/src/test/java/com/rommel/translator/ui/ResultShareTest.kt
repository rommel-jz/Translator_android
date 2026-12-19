package com.rommel.translator.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

class ResultShareTest {
    @get:Rule val temp = TemporaryFolder()
    private val cache get() = temp.root.resolve("share_tmp")
    private val a = FileEntry("a", "说明.txt", "text/plain", 3, false, 1)
    private val d = FileEntry("d", "空", "dir", 0, true)
    private val list: (String) -> List<FileEntry> = { if (it == "root") listOf(a, d) else emptyList() }

    private suspend fun pack(
        scan: (String) -> List<FileEntry> = list,
        read: (FileEntry) -> InputStream? = { "abc".byteInputStream() },
        send: (File) -> Unit
    ) = prepareResultShare(temp.root, "root", scan, read, send = send)

    @Test fun `连续分享各自保留内容和空目录且不增加根层`() = runBlocking {
        val sent = mutableListOf<File>()
        pack { sent.add(it) }
        pack(read = { "xyz".byteInputStream() }) { sent.add(it) }
        assertEquals(2, sent.distinct().size)
        assertEquals(sent.toSet(), cache.listFiles()!!.toSet())
        assertEquals(listOf("abc", "xyz"), sent.map { file ->
            assertEquals("zip", file.extension)
            ZipFile(file).use { zip ->
                assertTrue(zip.getEntry("空/").isDirectory)
                zip.getInputStream(zip.getEntry("说明.txt")).reader().readText()
            }
        })
    }

    @Test fun `未能读取或长度不符时不交出空文件或半包`() = runBlocking {
        val old = temp.newFolder("share_tmp").resolve("old.zip").apply { writeText("old") }
        for (data in listOf(null, "", "a", "abcd")) {
            val failure = runCatching {
                pack(read = { data?.byteInputStream() }) { fail("不应启动分享") }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(listOf(old), cache.listFiles()!!.toList())
            assertEquals("old", old.readText())
        }
    }

    @Test fun `文件不存在或目录无法完整列出时终止`() = runBlocking {
        for (root in listOf(emptyList(), listOf(d))) {
            val failure = runCatching {
                pack(scan = { if (it == "root") root else error("目录读取失败") }) { fail("不应启动分享") }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(cache.listFiles().isNullOrEmpty())
        }
    }

    @Test fun `子目录内容或同名文件在打包期间变化会停止分享`() = runBlocking {
        for (after in listOf(emptyList(), listOf(a.copy(modified = 2)), listOf(a, a.copy(docId = "b")))) {
            var read = false
            val failure = runCatching {
                pack(scan = { id -> if (id == "root") listOf(d) else if (read) after else listOf(a) },
                    read = { read = true; "abc".byteInputStream() }) { fail("不应启动分享") }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(cache.listFiles().isNullOrEmpty())
        }
    }

    @Test fun `读取顺序变化和空文件不会误报`() = runBlocking {
        val items = listOf(a.copy(size = 0), d)
        var read = false
        var sent = false
        pack(scan = { if (it != "root") emptyList() else if (read) items.reversed() else items },
            read = { read = true; "".byteInputStream() }) {
            ZipFile(it).use { zip -> assertEquals(0L, zip.getEntry(a.name).size) }
            sent = true
        }
        assertTrue(sent)
    }

    @Test fun `准备中取消和系统分享启动失败均只撤回当前缓存`() = runBlocking {
        val sent = mutableListOf<File>()
        pack { sent.add(it) }
        val cancelled = runCatching {
            pack(read = { throw CancellationException() }) { fail("不应启动分享") }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        val failed = runCatching { pack { error("无法启动分享") } }.exceptionOrNull()
        assertEquals("无法启动分享", failed?.message)
        assertEquals(sent, cache.listFiles()!!.toList())
    }
}
