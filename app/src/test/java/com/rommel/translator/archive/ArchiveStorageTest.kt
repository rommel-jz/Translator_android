package com.rommel.translator.archive

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.util.Random
import java.util.concurrent.CancellationException

class ArchiveStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `实际是带五 GiB 前缀的 ZIP 时只缓存有效区间并准确上报字节`() {
        val archive = temp.newFile("real.zip")
        ArchiveFixtures.writeZip(archive, mapOf("a.txt" to "data".toByteArray()))
        val source = temp.newFile("sample.7z")
        val prefix = 5L shl 30
        RandomAccessFile(source, "rw").use {
            it.seek(prefix)
            it.write(archive.readBytes())
            it.write(ByteArray(120))
        }
        val work = temp.newFolder()
        var processed = 0L
        val result = ArchivePreparer.prepareStreams(
            listOf({ object : FileInputStream(source) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    check(channel.position() >= prefix) { "不应读取前缀" }
                    return super.read(b, off, len)
                }
            } }), listOf(source.length()), ArchiveFormat.SEVEN_Z, source.name, work,
            onBytes = { copied, total ->
                assertEquals(archive.length(), total)
                processed = copied
            }
        ) {}
        assertEquals(archive.length(), processed)
        assertEquals(ArchiveFormat.ZIP, result.format)
        assertArrayEquals(archive.readBytes(), result.file.readBytes())
        assertEquals(prefix + archive.length() + 120, source.length())
        assertEquals(archive.length(), work.listFiles()!!.sumOf { it.length() })
        val direct = source.inputStream().use { ArchivePreviewer.listSeekable(it, source.length(), source.name, null) }
        assertEquals("a.txt", direct?.entries?.single()?.name)
    }

    @Test fun `不可随机读取的伪装 ZIP 在初始缓存内去前缀 适用重叠读写与尾部数据`() {
        val archive = temp.newFile("real.zip")
        val data = ByteArray(850_000).also { Random(42).nextBytes(it) }
        ArchiveFixtures.writeZip(archive, mapOf("data.bin" to data))
        val bytes = byteArrayOf(1, 2, 3) + archive.readBytes() + ByteArray(80)
        val work = temp.newFolder()
        var original: File? = null
        val result = ArchivePreparer.prepareStreams(
            listOf({ bytes.inputStream() }), listOf(bytes.size.toLong()), ArchiveFormat.UNKNOWN, "input.bin", work
        ) { original = work.listFiles()!!.single() }
        assertEquals(original, result.file)
        assertArrayEquals(archive.readBytes(), result.file.readBytes())
    }

    @Test fun `数字分卷拼接后在原缓存内整理带前缀 7z`() {
        val archive = temp.newFile("real.7z")
        ArchiveFixtures.write7z(archive, mapOf("a.txt" to ByteArray(120)), dictionarySize = 65536)
        val data = ByteArray(600) + archive.readBytes()
        val work = temp.newFolder()
        var original: File? = null
        val prepared = ArchivePreparer.prepareStreams(
            listOf({ data.inputStream(0, 604) }, { data.inputStream(604, data.size - 604) }),
            listOf(604, data.size - 604L), ArchiveFormat.SEVEN_Z, "game.7z", work
        ) { original = work.listFiles()!!.single() }
        assertEquals(original, prepared.file)
        assertArrayEquals(archive.readBytes(), prepared.file.readBytes())
    }

    @Test fun `原地整理时可取消 失败后不保留半截文件`() {
        val archive = temp.newFile("a.zip")
        ArchiveFixtures.writeZip(archive, mapOf("hello" to ByteArray(100)))
        val bytes = ByteArray(64) + archive.readBytes()
        val work = temp.newFolder()
        var full = false
        assertThrows(CancellationException::class.java) {
            ArchivePreparer.prepareStreams(
                listOf({ bytes.inputStream() }), listOf(bytes.size.toLong()), ArchiveFormat.ZIP, "a.zip", work,
                onBytes = { _, _ -> if (full) throw CancellationException() }
            ) { full = it == 100 }
        }
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test fun `只读取有效段时如果源文件仍在增长则中止并清理临时文件`() {
        val archive = temp.newFile("a.zip")
        ArchiveFixtures.writeZip(archive, mapOf("hello" to ByteArray(100)))
        val source = temp.newFile("a.mp4")
        source.writeBytes(ByteArray(256) + archive.readBytes())
        val work = temp.newFolder()
        assertThrows(IllegalStateException::class.java) {
            ArchivePreparer.prepareStreams(
                listOf({ source.inputStream() }), listOf(source.length()), ArchiveFormat.ZIP, source.name, work,
                onBytes = { _, _ -> source.appendBytes(byteArrayOf(1)) }
            ) {}
        }
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test fun `未知分卷大小上报累计字节 不提前显示百分之百`() {
        val data = ByteArray(600_000).also { Random(42).nextBytes(it) }
        val totals = mutableListOf<Long>()
        val bytes = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        ArchivePreparer.prepareStreams(
            listOf({ data.inputStream() }, { data.inputStream() }), listOf(0, data.size.toLong()),
            ArchiveFormat.SEVEN_Z, "a.7z", temp.newFolder(),
            onBytes = { copied, total -> totals.add(total); bytes.add(copied) }
        ) { progress.add(it) }
        assertTrue(bytes.size > 2)
        assertEquals(1_200_000L, bytes.last())
        assertTrue(totals.all { it == 0L })
        assertEquals(listOf(0, 100), progress)
    }

    @Test fun `直接预览 ZIP 支持非 UTF8 文件名且复查源文件大小`() {
        val file = temp.newFile("test.zip")
        ZipArchiveOutputStream(file).use {
            it.setEncoding("GBK")
            it.putArchiveEntry(ZipArchiveEntry("中文目录/说明.txt"))
            it.write(ByteArray(200))
            it.closeArchiveEntry()
        }
        file.inputStream().use {
            assertNull(ArchivePreviewer.listSeekable(it, file.length() + 1L, file.name, null))
            assertEquals(0L, it.channel.position())
            val result = ArchivePreviewer.listSeekable(it, file.length(), file.name, null)!!
            assertEquals("中文目录/说明.txt", result.entries.single().name)
            assertEquals(200L, result.totalSize)
        }
    }

    @Test fun `直接预览 7z 读取条目和最大文件大小`() {
        val archive = temp.newFile("a.7z")
        ArchiveFixtures.write7z(archive, mapOf("a" to ByteArray(80), "b" to ByteArray(400)), dictionarySize = 65536)
        val result = archive.inputStream().use {
            ArchivePreviewer.listSeekable(it, archive.length(), archive.name, null, limit = 1)
        }!!
        assertEquals(2, result.totalCount)
        assertEquals(480L, result.totalSize)
        assertEquals(400L, result.largestFile)
        assertEquals(1, result.entries.size)
    }

    @Test fun `逐文件释放时仅需额外预留最大条目而非整包`() {
        val archive = temp.newFile("a.zip")
        ArchiveFixtures.writeZip(archive, mapOf("small.txt" to ByteArray(20), "big.bin" to ByteArray(90)))
        val prepared = ArchivePreparer.Prepared(archive, ArchiveFormat.ZIP)
        val estimate = StorageCheck.estimateOutput(prepared, archive.name, null)!!
        assertTrue(estimate.entries.isEmpty())
        assertEquals(110L, estimate.totalSize)
        assertEquals(90L, estimate.largestFile)
        assertEquals(190L, StorageCheck.remainingNeeded(10, 110, true, 90))
        assertEquals(110L, StorageCheck.remainingNeeded(100, 110, true, 90))
        assertEquals(110L, StorageCheck.remainingNeeded(1, 110, false, 90))
        assertEquals(Long.MAX_VALUE, StorageCheck.remainingNeeded(1, Long.MAX_VALUE - 1, true, 50))
    }
}
