package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class ZipCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file get() = File(tmp.root, "resume/zip.bin")
    private val log get() = ZipCheckpoint(file)
    private val header = ZipCheckpoint.Header("源包和任务标识", "content://root", "游戏 (1)")
    private val dir = ZipCheckpoint.Record("声音", "content://sounds", true, 0, 0)
    private val first = ZipCheckpoint.Record("声音/🎵.wav", "content://song", false, 6_000_000_000L, 42)

    @Test
    fun `重启后复原原目录和文件并只保留最新的临时文档`() {
        assertNull(log.read())
        log.start(header)
        assertEquals(ZipCheckpoint.State(header, emptyList(), null), log.read())
        log.complete(dir)
        log.pending(ZipCheckpoint.Pending(first.path, "content://tmp1"))
        val next = ZipCheckpoint.Pending(first.path, "content://tmp2")
        log.pending(next)
        assertEquals(ZipCheckpoint.State(header, listOf(dir), next), log.read())
        log.complete(first)
        assertEquals(ZipCheckpoint.State(header, listOf(dir, first), null), log.read())
        log.clear()
        log.clear()
        assertNull(log.read())
    }

    @Test
    fun `第七十个文件写入时重启不会把它当成完成项`() {
        log.start(header)
        val done = (1..69).map { ZipCheckpoint.Record("$it.txt", "content://$it", false, it.toLong(), 123) }
        done.forEach { log.complete(it) }
        val prefix = file.readBytes()
        val current = ZipCheckpoint.Pending("70.txt", "content://part")
        log.pending(current)
        assertArrayEquals(prefix, file.readBytes().copyOf(prefix.size))
        assertEquals(ZipCheckpoint.State(header, done, current), log.read())
    }

    @Test
    fun `不允许覆盖已有断点`() {
        log.start(header)
        log.complete(first)
        assertThrows(IOException::class.java) { log.start(header.copy(identity = "other")) }
        assertEquals(listOf(first), log.read()!!.records)
    }

    @Test
    fun `拒绝重复完成和临时文档与完成项错配`() {
        log.start(header)
        log.complete(first)
        log.complete(first)
        assertThrows(IOException::class.java) { log.read() }
        log.clear()
        log.start(header)
        log.pending(ZipCheckpoint.Pending("另一个文件", "content://temporary"))
        log.complete(first)
        assertThrows(IOException::class.java) { log.read() }
    }

    @Test
    fun `截断或篡改已完成文件记录时拒绝恢复`() {
        log.start(header)
        log.complete(dir)
        log.complete(first)
        val bytes = file.readBytes()
        for (n in listOf(0, 2, bytes.size - 1, bytes.size - 11)) {
            file.writeBytes(bytes.copyOf(n))
            assertThrows(IOException::class.java) { log.read() }
        }
        bytes[bytes.lastIndex - 6] = (bytes[bytes.lastIndex - 6].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(IOException::class.java) { log.read() }
    }

    @Test
    fun `错误帧长和超大断点不会引起大内存分配`() {
        log.start(header)
        file.appendBytes(byteArrayOf(127, -1, -1, -1))
        assertThrows(IOException::class.java) { log.read() }
        RandomAccessFile(file, "rw").use { it.setLength(64L * 1024 * 1024 + 1) }
        assertThrows(IOException::class.java) { log.read() }
    }
}
