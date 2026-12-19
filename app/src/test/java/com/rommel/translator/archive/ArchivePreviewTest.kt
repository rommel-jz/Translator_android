package com.rommel.translator.archive

import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchivePreviewTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun makeZip(): File {
        val file = folder.newFile("preview.zip")
        ZipArchiveOutputStream(file).use { zos ->
            zos.putArchiveEntry(ZipArchiveEntry("a.txt"))
            zos.write(ByteArray(5))
            zos.closeArchiveEntry()
            zos.putArchiveEntry(ZipArchiveEntry("sub/"))
            zos.closeArchiveEntry()
            zos.putArchiveEntry(ZipArchiveEntry("sub/b.bin"))
            zos.write(ByteArray(10))
            zos.closeArchiveEntry()
        }
        return file
    }

    @Test
    fun `ZIP 预览列出文件数量与解压后总大小`() {
        val preview = ArchivePreviewer.list(makeZip(), ArchiveFormat.ZIP, "preview.zip", null)
        assertEquals(2, preview.totalCount)
        assertEquals(15L, preview.totalSize)
        assertEquals(listOf("a.txt", "sub/b.bin"), preview.entries.map { it.name })
        assertEquals(5L, preview.entries[0].size)
        assertFalse(preview.truncated)
    }

    @Test
    fun `预览条目数量受 limit 限制并标记截断`() {
        val preview = ArchivePreviewer.list(makeZip(), ArchiveFormat.ZIP, "preview.zip", null, limit = 1)
        assertEquals(2, preview.totalCount)
        assertEquals(1, preview.entries.size)
        assertTrue(preview.truncated)
    }

    @Test
    fun `十万条 ZIP64 记录只保留前两百条并完整统计全包`() {
        val file = folder.newFile("many.zip")
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            repeat(100_000) { index ->
                zip.putNextEntry(ZipEntry("$index.txt").apply {
                    method = ZipEntry.STORED
                    size = 0L
                    crc = 0L
                })
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("end.txt"))
            zip.write("tail".toByteArray())
            zip.closeEntry()
        }
        val result = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null)
        assertEquals(100_001, result.totalCount)
        assertEquals(4L, result.totalSize)
        assertEquals(200, result.entries.size)
        assertEquals("199.txt", result.entries.last().name)
        assertTrue(result.truncated)
        ArchiveProbe(file, ArchiveFormat.ZIP, emptyList()).use { assertFalse(it.isEncrypted()) }
    }

    @Test
    fun `仅读统计时跳过目录并从 ZIP64 扩展字段读取大小`() {
        val file = folder.newFile("sizes.zip")
        ZipArchiveOutputStream(file).use { zip ->
            zip.setUseZip64(Zip64Mode.Always)
            zip.putArchiveEntry(ZipArchiveEntry("docs/"))
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("docs/说明.txt").apply { comment = "有注释" })
            zip.write(ByteArray(37))
            zip.closeArchiveEntry()
        }
        val result = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null, limit = 0)
        assertEquals(1, result.totalCount)
        assertEquals(37L, result.totalSize)
        assertTrue(result.entries.isEmpty())
        assertTrue(result.truncated)
    }

    @Test
    fun `从 ZIP 目录保留加密标记`() {
        val file = File(folder.root, "encrypted.zip")
        ArchiveFixtures.writeEncryptedZip(file, "test.txt", ByteArray(5), "sample")
        val result = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null)
        assertEquals(5L, result.totalSize)
        assertTrue(result.entries.single().encrypted)
    }

    @Test
    fun `原生分卷 ZIP 仍使用完整卷组预览`() {
        val dir = folder.newFolder("split")
        val file = File(dir, "split.zip")
        val payload = ByteArray(160_000)
        ArchiveFixtures.writeSplitZip(file, mapOf("app.apk" to payload), 65_536)
        val volumes = dir.listFiles()!!.sortedBy { it.name }
        assertTrue(volumes.size > 1)
        val result = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null, volumes)
        assertEquals("app.apk", result.entries.single().name)
        assertEquals(payload.size.toLong(), result.totalSize)
    }

    @Test
    fun `从 Unicode 路径扩展读取文件名并跳过编码猜测`() {
        val file = folder.newFile("names.zip")
        ZipArchiveOutputStream(file).use { zip ->
            zip.setEncoding("GBK")
            zip.setCreateUnicodeExtraFields(ZipArchiveOutputStream.UnicodeExtraFieldPolicy.ALWAYS)
            zip.putArchiveEntry(ZipArchiveEntry("中文说明.txt"))
            zip.write(byteArrayOf(1))
            zip.closeArchiveEntry()
        }
        assertNull(ZipNameEncoding.detect(file))
        val result = ArchivePreviewer.list(file, ArchiveFormat.ZIP, file.name, null)
        assertEquals("中文说明.txt", result.entries.single().name)
    }

    @Test
    fun `GBK 文件名在预览中显示正常`() {
        val file = folder.newFile("gbk-preview.zip")
        ZipArchiveOutputStream(file).use { zos ->
            zos.setEncoding("GBK")
            zos.putArchiveEntry(ZipArchiveEntry("中文目录/说明.txt"))
            zos.write(ByteArray(3))
            zos.closeArchiveEntry()
        }
        val preview = ArchivePreviewer.list(file, ArchiveFormat.ZIP, "gbk-preview.zip", null)
        assertEquals(listOf("中文目录/说明.txt"), preview.entries.map { it.name })
    }

    @Test
    fun `GZ 单文件压缩包预览返回一个条目且大小未知`() {
        val file = folder.newFile("single.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write("hello".toByteArray()) }
        val preview = ArchivePreviewer.list(file, ArchiveFormat.GZIP, "single.tar.gz", null)
        assertEquals(1, preview.totalCount)
        assertTrue(preview.hasUnknownSize)
    }

    @Test
    fun `前置数据 ZIP 伪装包可正常预览`() {
        val dir = folder.newFolder("prefixed-zip-preview")
        val prefix = ByteArray(4096) { (it * 7 % 251).toByte() }
        val file = File(dir, "az_hidden.zip")
        ArchiveFixtures.writePrefixedZip(
            file, prefix,
            linkedMapOf("a.txt" to ByteArray(7), "dir/b.txt" to ByteArray(3))
        )
        val preview = ArchivePreviewer.list(file, ArchiveFormat.ZIP, "az_hidden.zip", null)
        assertEquals(listOf("a.txt", "dir/b.txt"), preview.entries.map { it.name })
        assertEquals(10L, preview.totalSize)

        // 格式未知时也应按实际内容识别出 ZIP
        val previewUnknown = ArchivePreviewer.list(file, ArchiveFormat.UNKNOWN, "az_hidden.zip", null)
        assertEquals(2, previewUnknown.totalCount)
    }

    @Test
    fun `前置数据 7z 伪装包可正常预览`() {
        val dir = folder.newFolder("prefixed-7z-preview")
        val real = File(dir, "real.7z")
        ArchiveFixtures.write7z(real, mapOf("game/script.txt" to "hello".toByteArray()))
        val prefix = ByteArray(2048) { (it % 173).toByte() }
        val disguised = File(dir, "AZ.7z")
        ArchiveFixtures.writePrefixedFile(disguised, prefix, real)

        val preview = ArchivePreviewer.list(disguised, ArchiveFormat.SEVEN_Z, "AZ.7z", null)
        assertEquals(listOf("game/script.txt"), preview.entries.map { it.name })
        assertEquals(5L, preview.totalSize)
    }

    @Test
    fun `图片前缀加 ZIP64 XZ 伪装包可正常预览`() {
        val dir = folder.newFolder("zip64-xz-preview")
        val prefix = ByteArray(4096) { (it * 3 % 251).toByte() }
        prefix[0] = 0xFF.toByte()
        prefix[1] = 0xD8.toByte()
        val disguised = File(dir, "AZ.7z")
        ArchiveFixtures.writeXzZip64Prefixed(disguised, prefix, "说明.txt", "a".repeat(1234).toByteArray())

        val preview = ArchivePreviewer.list(disguised, ArchiveFormat.SEVEN_Z, "AZ.7z", null)
        assertEquals(listOf("说明.txt"), preview.entries.map { it.name })
        assertEquals(1234L, preview.totalSize)
    }

    @Test
    fun `ZIP 方法 14 LZMA 条目可正常预览`() {
        val dir = folder.newFolder("zip-lzma-preview")
        val file = File(dir, "lzma.zip")
        ArchiveFixtures.writeLzmaZip(file)
        val preview = ArchivePreviewer.list(file, ArchiveFormat.ZIP, "lzma.zip", null)
        assertEquals(listOf("a.txt"), preview.entries.map { it.name })
        assertEquals(300L, preview.totalSize)
    }
}
