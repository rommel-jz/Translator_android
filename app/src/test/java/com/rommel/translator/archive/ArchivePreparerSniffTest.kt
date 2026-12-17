package com.rommel.translator.archive

import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ArchivePreparerSniffTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `按文件头识别 zip 7z rar tar`() {
        val dir = temp.newFolder("sniff1")

        val zip = File(dir, "a.zip").also { ArchiveFixtures.writeZip(it, mapOf("a.txt" to "hi".toByteArray())) }
        assertEquals(ArchiveFormat.ZIP, ArchivePreparer.sniffFormat(zip))

        val sevenZ = File(dir, "a.7z").also { ArchiveFixtures.write7z(it, mapOf("a.txt" to "hi".toByteArray())) }
        assertEquals(ArchiveFormat.SEVEN_Z, ArchivePreparer.sniffFormat(sevenZ))

        val tar = File(dir, "a.tar").also { ArchiveFixtures.writeTar(it, mapOf("a.txt" to "hi".toByteArray())) }
        assertEquals(ArchiveFormat.TAR, ArchivePreparer.sniffFormat(tar))

        val rar4 = File(dir, "rar4.rar").also { ArchiveFixtures.copyResource("samples/rar/rar4.rar", it) }
        assertEquals(ArchiveFormat.RAR, ArchivePreparer.sniffFormat(rar4))

        val rar5 = File(dir, "rar5.rar").also { ArchiveFixtures.copyResource("samples/rar/rar5.rar", it) }
        assertEquals(ArchiveFormat.RAR, ArchivePreparer.sniffFormat(rar5))
    }

    @Test
    fun `按文件头识别 gz bz2 xz`() {
        val dir = temp.newFolder("sniff2")

        val gz = File(dir, "a.gz").also {
            ArchiveFixtures.writeCompressedStream(it, CompressorStreamFactory.GZIP, "hello".toByteArray())
        }
        assertEquals(ArchiveFormat.GZIP, ArchivePreparer.sniffFormat(gz))

        val bz2 = File(dir, "a.bz2").also {
            ArchiveFixtures.writeCompressedStream(it, CompressorStreamFactory.BZIP2, "hello".toByteArray())
        }
        assertEquals(ArchiveFormat.BZIP2, ArchivePreparer.sniffFormat(bz2))

        // XZ 文件头魔数：FD 37 7A 58 5A 00
        val xz = File(dir, "a.xz").also {
            it.writeBytes(byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00, 0x00, 0x04))
        }
        assertEquals(ArchiveFormat.XZ, ArchivePreparer.sniffFormat(xz))
    }

    @Test
    fun `无法识别或过短的文件返回 null`() {
        val dir = temp.newFolder("sniff3")
        val plain = File(dir, "plain.txt").also { it.writeText("just some text, not an archive") }
        assertNull(ArchivePreparer.sniffFormat(plain))

        val tiny = File(dir, "tiny.bin").also { it.writeBytes(byteArrayOf(1, 2)) }
        assertNull(ArchivePreparer.sniffFormat(tiny))

        // 视频前缀 + ZIP 的伪装包，文件头不是 ZIP，嗅探应返回 null（由 VolumeResolver/解压器再处理）
        val fakeMp4Prefix = ByteArray(64) { 0x20 }
        fakeMp4Prefix[4] = 'f'.code.toByte()
        fakeMp4Prefix[5] = 't'.code.toByte()
        fakeMp4Prefix[6] = 'y'.code.toByte()
        fakeMp4Prefix[7] = 'p'.code.toByte()
        val disguised = File(dir, "movie.mp4").also {
            ArchiveFixtures.writePrefixedZip(it, fakeMp4Prefix, mapOf("a.txt" to "hi".toByteArray()))
        }
        assertNull(ArchivePreparer.sniffFormat(disguised))
    }
}
