package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ArchivePreviewer
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

class BrowserFileToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = FileEntry("A", "a.txt", "text/plain", 3, false, 10)
    private val b = a.copy(docId = "B", name = "b.txt")
    private val c = a.copy(docId = "C", name = "c.txt")
    private val folder = FileEntry("D", "目录", "", 0, true, 11)
    private val empty = folder.copy(docId = "E", name = "空")

    @Test
    fun `多个文件和文件夹打包能保留空目录和同名文件`() = runBlocking {
        val zip = temp.newFile("out.zip")
        writeSelectionZip(listOf(a, b.copy(name = a.name), folder), ZipSpeed.NORMAL, "", zip.outputStream(),
            children = { if (it == folder) listOf(empty, c) else emptyList() },
            open = { it.docId.repeat(3).byteInputStream() })
        java.util.zip.ZipFile(zip).use {
            assertEquals("AAA", it.getInputStream(it.getEntry("a.txt")).reader().readText())
            assertEquals("BBB", it.getInputStream(it.getEntry("a (1).txt")).reader().readText())
            assertEquals("CCC", it.getInputStream(it.getEntry("目录/c.txt")).reader().readText())
            assertTrue(it.getEntry("目录/空/").isDirectory)
        }
    }

    @Test
    fun `用户设置密码后生成可读的 AES ZIP`() = runBlocking {
        val zip = temp.newFile("out.zip")
        writeSelectionZip(listOf(a), ZipSpeed.FAST, "test only", zip.outputStream(),
            children = { emptyList() }, open = { "abc".byteInputStream() })
        ZipFile(zip, "test only".toCharArray()).use {
            val header = it.fileHeaders.single()
            assertEquals(EncryptionMethod.AES, header.encryptionMethod)
            assertEquals("abc", it.getInputStream(header).bufferedReader().use { reader -> reader.readText() })
        }
    }

    @Test
    fun `译盒新建的普通和加密 ZIP 均能从预览只提取 APK`() = runBlocking {
        for (password in listOf("", "sample")) {
            val zip = temp.newFile()
            val apk = c.copy(name = "game.apk")
            writeSelectionZip(listOf(a, folder), ZipSpeed.NORMAL, password, zip.outputStream(),
                children = { listOf(apk) }, open = { it.docId.repeat(3).byteInputStream() })
            val files = ArchivePreviewer.list(zip, ArchiveFormat.ZIP, "game.zip", password, apkOnly = true)
            val chosen = requireNotNull(files.singleApkForExtraction())
            val result = temp.newFolder()
            assertTrue(ArchiveExtractor.extract(zip, ArchiveFormat.ZIP, "game.zip", password, result,
                selected = listOf(chosen)) { _, _ -> })
            assertEquals("CCC", result.resolve("目录/game.apk").readText())
            assertFalse(result.resolve("a.txt").exists())
        }
    }

    @Test
    fun `拒绝危险名称 目录循环和源流提前结束`() = runBlocking {
        for (entry in listOf(a.copy(name = "../file"), folder, a)) {
            val result = runCatching {
                writeSelectionZip(listOf(entry), ZipSpeed.SMALL, "", ByteArrayOutputStream(),
                    children = { listOf(folder) }, open = { "xy".byteInputStream() })
            }
            assertTrue(result.isFailure)
        }
    }

    @Test
    fun `只对同尺寸普通文件比较内容 同大小不同内容不能归组`() = runBlocking {
        val reads = mutableListOf<String>()
        val matches = findDuplicates(listOf(a, b, c, folder, a.copy(docId = "F", size = 99))) {
            reads.add(it.docId)
            (if (it == c) "xyz" else "abc").byteInputStream()
        }
        assertEquals(listOf("A", "B", "C"), reads)
        assertEquals(listOf(a, b), matches.single().files)
    }

    @Test
    fun `只删手选项且每组必须至少保留一份`() = runBlocking {
        val open = { _: FileEntry -> "abc".byteInputStream() }
        val matches = findDuplicates(listOf(a, b, c), open)
        val deleted = mutableListOf<String>()
        fun record(item: FileEntry) = deleted.add(item.docId)
        for (ids in listOf(emptySet(), setOf("A", "B", "C"), setOf("B"))) {
            removeDuplicates(matches, ids, open, { true }, ::record)
        }
        assertEquals(listOf("B"), deleted)
    }

    @Test
    fun `确认后任一副本内容改变或保留项不可用则跳过`() = runBlocking {
        val matches = findDuplicates(listOf(a, b)) { "abc".byteInputStream() }
        val deleted = mutableListOf<String>()
        for (changed in listOf(a, b, null)) {
            removeDuplicates(matches, setOf("B"),
                { (if (it == changed) "xyz" else "abc").byteInputStream() },
                { changed != null || it != a }, { deleted.add(it.docId) })
        }
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `云端单个文件无法读取时仍可比较其余副本`() = runBlocking {
        val matches = findDuplicates(listOf(a, b, c)) {
            if (it == b) throw IOException("offline")
            "abc".byteInputStream()
        }
        assertEquals(listOf(a, c), matches.single().files)
    }

    @Test
    fun `停止查重不会继续读取或误报结果`() = runBlocking {
        val result = runCatching { findDuplicates(listOf(a, b)) { throw CancellationException() } }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
