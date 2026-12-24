package com.rommel.translator.archive

import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ArchiveExtractorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun extract(
        archive: File,
        format: ArchiveFormat,
        dest: File,
        displayName: String = archive.name,
        password: String? = null,
        volumeFiles: List<File> = emptyList()
    ) {
        val progress = ArrayList<Int>()
        ArchiveExtractor.extract(archive, format, displayName, password, dest, volumeFiles) { p, _ ->
            progress.add(p)
        }
        assertTrue("解压过程应回调进度", progress.isNotEmpty())
    }

    /** 用一组文件模拟 ArchivePreparer.prepareStreams 的输入 */
    private fun prepareFiles(
        files: List<File>,
        format: ArchiveFormat,
        archiveName: String,
        workDir: File
    ): ArchivePreparer.Prepared {
        val openers = files.map { f -> { f.inputStream() as java.io.InputStream } }
        val sizes = files.map { it.length() }
        return ArchivePreparer.prepareStreams(openers, sizes, format, archiveName, workDir) {}
    }

    // ---------- ZIP ----------

    @Test
    fun `普通 ZIP 解压出文件与子目录`() {
        val dir = temp.newFolder("zip")
        val archive = File(dir, "a.zip")
        val data = mapOf(
            "hello.txt" to "你好，世界".toByteArray(),
            "sub/inner.bin" to ByteArray(1024) { (it % 251).toByte() }
        )
        ArchiveFixtures.writeZip(archive, data)
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.ZIP, dest)

        assertEquals("你好，世界", File(dest, "hello.txt").readText())
        assertArrayEquals(data["sub/inner.bin"], File(dest, "sub/inner.bin").readBytes())
    }

    @Test
    fun `AES 加密 ZIP 密码正确可解压 密码错误或无密码报错`() {
        val dir = temp.newFolder("zip-aes")
        val archive = File(dir, "secret.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "secret.txt", "top-secret".toByteArray(), password = "s3cret", aes = true
        )

        val okDest = File(dir, "out-ok")
        extract(archive, ArchiveFormat.ZIP, okDest, password = "s3cret")
        assertEquals("top-secret", File(okDest, "secret.txt").readText())

        val wrongDest = File(dir, "out-wrong")
        try {
            extract(archive, ArchiveFormat.ZIP, wrongDest, password = "wrong")
            fail("错误密码应该抛异常")
        } catch (e: Exception) {
            assertTrue(e.needsArchivePassword())
        }

        val noPwdDest = File(dir, "out-nopwd")
        try {
            extract(archive, ArchiveFormat.ZIP, noPwdDest, password = null)
            fail("无密码应该抛异常")
        } catch (e: Exception) {
            assertTrue("报错信息应提示输入密码：${e.message}", e.message?.contains("密码") == true)
            assertTrue(e.needsArchivePassword())
        }
    }

    @Test
    fun `传统 ZipCrypto 加密 ZIP 密码正确可解压 密码错误报错`() {
        val dir = temp.newFolder("zip-zipcrypto")
        val archive = File(dir, "legacy.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "legacy.txt", "legacy-data".toByteArray(), password = "abc123", aes = false
        )

        val okDest = File(dir, "out-ok")
        extract(archive, ArchiveFormat.ZIP, okDest, password = "abc123")
        assertEquals("legacy-data", File(okDest, "legacy.txt").readText())

        val wrongDest = File(dir, "out-wrong")
        try {
            extract(archive, ArchiveFormat.ZIP, wrongDest, password = "bad")
            fail("错误密码应该抛异常")
        } catch (_: Exception) {
            // 预期失败
        }
    }

    @Test
    fun `分卷 ZIP 按 VolumResolver 顺序整理后可解压`() {
        val dir = temp.newFolder("zip-split")
        val splitZip = File(dir, "split.zip")
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        ArchiveFixtures.writeSplitZip(splitZip, mapOf("big.bin" to payload), splitLength = 65536)
        val volFiles = dir.listFiles()!!.filter { it.name.startsWith("split.") }
        assertTrue("应生成多个分卷", volFiles.size >= 3)

        val groups = VolumeResolver.groupNames(volFiles.map { it.name })
        assertEquals(1, groups.size)
        assertEquals("split.zip", groups[0].displayName)
        assertEquals("split.zip", groups[0].names.last())
        assertEquals(volFiles.size, groups[0].names.size)

        val prepared = prepareFiles(
            groups[0].names.map { File(dir, it) },
            ArchiveFormat.ZIP,
            "split.zip",
            File(dir, "work")
        )
        assertEquals(ArchiveFormat.ZIP, prepared.format)
        assertEquals(volFiles.size, prepared.volumeFiles.size)
        assertEquals("split.zip", prepared.file.name)

        val dest = File(dir, "out")
        extract(prepared.file, ArchiveFormat.ZIP, dest, displayName = "split.zip", volumeFiles = prepared.volumeFiles)
        assertArrayEquals(payload, File(dest, "big.bin").readBytes())
    }

    @Test
    fun `MP4 前缀加 ZIP 伪装包可按 ZIP 解压`() {
        val dir = temp.newFolder("zip-prefixed")
        val prefix = ByteArray(4096) { (it % 199).toByte() }
        prefix[4] = 'f'.code.toByte()
        prefix[5] = 't'.code.toByte()
        prefix[6] = 'y'.code.toByte()
        prefix[7] = 'p'.code.toByte()
        val archive = File(dir, "video.mp4")
        ArchiveFixtures.writePrefixedZip(archive, prefix, mapOf("data.txt" to "inside".toByteArray()))

        val destZip = File(dir, "out-zip")
        extract(archive, ArchiveFormat.ZIP, destZip, displayName = "video.mp4")
        assertEquals("inside", File(destZip, "data.txt").readText())

        // 扩展名是视频，VolumeResolver 兜底格式为 UNKNOWN，解压器也应自动识别出 ZIP 段
        val destUnknown = File(dir, "out-unknown")
        extract(archive, ArchiveFormat.UNKNOWN, destUnknown, displayName = "video.mp4")
        assertEquals("inside", File(destUnknown, "data.txt").readText())
    }

    @Test
    fun `加密 7z 的目录和内容都支持首次提示与输错后重新输入`() {
        // 两份示例均由 7-Zip 用相同的 Readme.txt 生成，headers 额外开启文件名加密。
        for (name in listOf("headers.7z", "content.7z")) {
            val dir = temp.newFolder(name)
            val archive = File(dir, name)
            ArchiveFixtures.copyResource("samples/7z/$name", archive)
            val missing = runCatching { extract(archive, ArchiveFormat.SEVEN_Z, File(dir, "missing")) }.exceptionOrNull()
            assertTrue("$name 无密码: $missing", missing?.needsArchivePassword() == true)
            val wrong = runCatching {
                extract(archive, ArchiveFormat.SEVEN_Z, File(dir, "incorrect"), password = "24680")
            }.exceptionOrNull()
            assertTrue("$name 错误密码: $wrong", wrong?.needsArchivePassword() == true)
            extract(archive, ArchiveFormat.SEVEN_Z, File(dir, "ok"), password = "13579")
            assertTrue(File(dir, "ok/Readme.txt").readText().contains("示例资料"))
        }
    }

    @Test
    fun `前置数据 7z 伪装包可解压`() {
        val dir = temp.newFolder("7z-prefixed")
        val real = File(dir, "real.7z")
        ArchiveFixtures.write7z(real, mapOf("x.txt" to "seven".toByteArray()))
        val prefix = ByteArray(4096) { (it * 13 % 251).toByte() }
        val archive = File(dir, "AZ.7z")
        ArchiveFixtures.writePrefixedFile(archive, prefix, real)

        val dest = File(dir, "out")
        extract(archive, ArchiveFormat.SEVEN_Z, dest, displayName = "AZ.7z")
        assertEquals("seven", File(dest, "x.txt").readText())
    }

    @Test
    fun `图片前缀加 ZIP64 XZ 伪装包可解压`() {
        val dir = temp.newFolder("zip64-xz-prefixed")
        val prefix = ByteArray(4096) { (it * 5 % 251).toByte() }
        prefix[0] = 0xFF.toByte()
        prefix[1] = 0xD8.toByte()
        val archive = File(dir, "AZ.7z")
        val content = "xz-in-zip64-prefixed 内容".toByteArray()
        ArchiveFixtures.writeXzZip64Prefixed(archive, prefix, "说明.txt", content)

        val dest = File(dir, "out")
        extract(archive, ArchiveFormat.SEVEN_Z, dest, displayName = "AZ.7z")
        assertEquals(String(content, Charsets.UTF_8), File(dest, "说明.txt").readText())
    }

    @Test
    fun `扩展名与实际内容不符时按文件头解压`() {
        val dir = temp.newFolder("mismatch-ext")
        // 扩展名是 .zip，实际是 7z
        val fakeZip = File(dir, "real.zip")
        ArchiveFixtures.write7z(fakeZip, mapOf("a.txt" to "seven-mismatch".toByteArray()))
        val dest = File(dir, "out-seven")
        extract(fakeZip, ArchiveFormat.ZIP, dest, displayName = "real.zip")
        assertEquals("seven-mismatch", File(dest, "a.txt").readText())

        // 扩展名是 .zip，实际是前置数据 + 7z
        val prefixed = File(dir, "prefixed.zip")
        val realSeven = File(dir, "inner.7z")
        ArchiveFixtures.write7z(realSeven, mapOf("b.txt" to "prefixed-seven".toByteArray()))
        ArchiveFixtures.writePrefixedFile(prefixed, ByteArray(2048) { 9 }, realSeven)
        val dest2 = File(dir, "out-prefixed")
        extract(prefixed, ArchiveFormat.ZIP, dest2, displayName = "prefixed.zip")
        assertEquals("prefixed-seven", File(dest2, "b.txt").readText())
    }

    @Test
    fun `前置数据 XZ 与 TAR 伪装包可解压`() {
        val dir = temp.newFolder("prefixed-xz-tar")
        val prefix = ByteArray(2048) { (it * 11 % 251).toByte() }

        val xzInner = File(dir, "inner.xz")
        ArchiveFixtures.writeCompressedStream(
            xzInner, CompressorStreamFactory.XZ, "xz-inside".toByteArray()
        )
        val xzDisguised = File(dir, "hidden.bin")
        ArchiveFixtures.writePrefixedFile(xzDisguised, prefix, xzInner)
        val xzDest = File(dir, "out-xz")
        extract(xzDisguised, ArchiveFormat.UNKNOWN, xzDest, displayName = "hidden.bin")
        assertEquals("xz-inside", File(xzDest, "hidden.bin").readText())

        val tarInner = File(dir, "inner.tar")
        ArchiveFixtures.writeTar(tarInner, mapOf("t.txt" to "tar-inside".toByteArray()))
        val tarDisguised = File(dir, "hidden.pic")
        ArchiveFixtures.writePrefixedFile(tarDisguised, prefix, tarInner)
        val tarDest = File(dir, "out-tar")
        extract(tarDisguised, ArchiveFormat.UNKNOWN, tarDest, displayName = "hidden.pic")
        assertEquals("tar-inside", File(tarDest, "t.txt").readText())
    }

    @Test
    fun `ZIP 方法 14 LZMA 条目可解压`() {
        val dir = temp.newFolder("zip-lzma")
        val archive = File(dir, "lzma.zip")
        ArchiveFixtures.writeLzmaZip(archive)
        val dest = File(dir, "out")
        extract(archive, ArchiveFormat.ZIP, dest, displayName = "lzma.zip")
        assertEquals("hello lzma zip ".repeat(20), File(dest, "a.txt").readText())
    }

    @Test
    fun `准备阶段会识别并切出前置数据伪装包`() {
        val dir = temp.newFolder("prepare-prefixed")
        val real = File(dir, "real.7z")
        ArchiveFixtures.write7z(real, mapOf("p.txt" to "p".toByteArray()))
        val disguised = File(dir, "AZ.7z")
        ArchiveFixtures.writePrefixedFile(disguised, ByteArray(1024) { 7 }, real)
        val work = File(dir, "work")

        val prepared = prepareFiles(listOf(disguised), ArchiveFormat.SEVEN_Z, "AZ.7z", work)
        assertEquals(ArchiveFormat.SEVEN_Z, prepared.format)
        assertEquals(ArchiveFormat.SEVEN_Z, ArchivePreparer.sniffFormat(prepared.file))
    }

    @Test
    fun `Zip Slip 路径穿越条目被跳过 正常文件仍可解出`() {
        val dir = temp.newFolder("zip-slip")
        val archive = File(dir, "evil.zip")
        ArchiveFixtures.writeZip(
            archive,
            mapOf(
                "ok.txt" to "fine".toByteArray(),
                "../evil.txt" to "pwned".toByteArray(),
                "sub/../../evil2.txt" to "pwned2".toByteArray()
            )
        )
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.ZIP, dest)

        assertEquals("fine", File(dest, "ok.txt").readText())
        assertFalse(File(dir, "evil.txt").exists())
        assertFalse(File(dir.parentFile, "evil2.txt").exists())
    }

    @Test
    fun `safeResolve 只允许目标目录内的路径`() {
        val root = temp.newFolder("safe-root")
        val dest = File(root, "out").apply { mkdirs() }

        assertNotNull(ArchiveExtractor.safeResolve(dest, "a/b.txt"))
        assertNotNull(ArchiveExtractor.safeResolve(dest, "a\\b.txt"))
        assertNull(ArchiveExtractor.safeResolve(dest, "../outside.txt"))
        assertNull(ArchiveExtractor.safeResolve(dest, "a/../../outside.txt"))
        assertNull(ArchiveExtractor.safeResolve(dest, ""))
        // 绝对路径前的斜杠会被去掉，仍落在目录内
        val abs = ArchiveExtractor.safeResolve(dest, "/a.txt")
        assertNotNull(abs)
        assertTrue(abs!!.canonicalPath.startsWith(dest.canonicalPath + File.separator))
    }

    // ---------- 7Z ----------

    @Test
    fun `7Z 解压出文件与子目录`() {
        val dir = temp.newFolder("7z")
        val archive = File(dir, "a.7z")
        val data = mapOf(
            "root.txt" to "seven".toByteArray(),
            "nested/deep.txt" to "deep-content".toByteArray()
        )
        ArchiveFixtures.write7z(archive, data)
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.SEVEN_Z, dest)

        assertEquals("seven", File(dest, "root.txt").readText())
        assertEquals("deep-content", File(dest, "nested/deep.txt").readText())
    }

    @Test
    fun `数字编号分卷 7z 按顺序合并后可解压`() {
        val dir = temp.newFolder("7z-split")
        val payload = ByteArray(120_000).also { java.util.Random(42).nextBytes(it) }
        val source = File(dir, "source.7z")
        ArchiveFixtures.write7z(source, mapOf("data.bin" to payload))
        val parts = ArchiveFixtures.splitToNumberedVolumes(
            source,
            File(dir, "game.7z").path,
            chunkSize = 40_000
        )
        source.delete()
        assertTrue("应切成多个数字分卷", parts.size >= 3)
        val groups = VolumeResolver.groupNames(dir.listFiles()!!.map { it.name })
        assertEquals(1, groups.size)
        assertEquals("game.7z", groups[0].displayName)
        assertEquals(parts.map { it.name }, groups[0].names)

        val prepared = prepareFiles(
            groups[0].names.map { File(dir, it) },
            ArchiveFormat.SEVEN_Z,
            "game.7z",
            File(dir, "work")
        )
        assertEquals(ArchiveFormat.SEVEN_Z, prepared.format)
        assertTrue(prepared.volumeFiles.isEmpty())

        val dest = File(dir, "out")
        extract(prepared.file, ArchiveFormat.SEVEN_Z, dest, displayName = "game.7z")
        assertArrayEquals(payload, File(dest, "data.bin").readBytes())
    }

    @Test
    fun `首卷带删的四卷 7z 从目录筛选到解压均使用原文件`() {
        val dir = temp.newFolder("marked-volumes")
        val payload = ByteArray(100_000).also { java.util.Random(18).nextBytes(it) }
        val source = temp.newFile("source.7z")
        ArchiveFixtures.write7z(source, mapOf("data.bin" to payload))
        val parts = ArchiveFixtures.splitToNumberedVolumes(source, File(dir, "AZ.7z(1)(1)").path, 30_000)
        assertEquals(4, parts.size)
        val first = File(dir, "AZ.7z(1)(1).001删")
        assertTrue(parts.first().renameTo(first))

        val names = dir.list()!!.sortedDescending().filter(VolumeResolver::isArchiveName)
        val group = VolumeResolver.groupNames(names).single()
        val prepared = prepareFiles(group.names.map { File(dir, it) }, group.format, group.displayName, temp.newFolder())
        val dest = temp.newFolder()
        extract(prepared.file, prepared.format, dest, group.displayName)
        assertArrayEquals(payload, File(dest, "data.bin").readBytes())
        assertEquals(listOf(first.name) + parts.drop(1).map { it.name }, dir.list()!!.sorted())
    }

    // ---------- TAR / 单文件压缩流 ----------

    @Test
    fun `TAR 解压出文件`() {
        val dir = temp.newFolder("tar")
        val archive = File(dir, "a.tar")
        ArchiveFixtures.writeTar(archive, mapOf("a.txt" to "tar-data".toByteArray(), "d/b.txt" to "b".toByteArray()))
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.TAR, dest)

        assertEquals("tar-data", File(dest, "a.txt").readText())
        assertEquals("b", File(dest, "d/b.txt").readText())
    }

    @Test
    fun `GZ 单文件按去掉后缀的文件名解压`() {
        val dir = temp.newFolder("gz")
        val archive = File(dir, "hello.txt.gz")
        ArchiveFixtures.writeCompressedStream(archive, CompressorStreamFactory.GZIP, "gzip-content".toByteArray())
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.GZIP, dest, displayName = "hello.txt.gz")

        assertEquals("gzip-content", File(dest, "hello.txt").readText())
    }

    @Test
    fun `BZ2 单文件解压`() {
        val dir = temp.newFolder("bz2")
        val archive = File(dir, "hello.txt.bz2")
        ArchiveFixtures.writeCompressedStream(archive, CompressorStreamFactory.BZIP2, "bzip2-content".toByteArray())
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.BZIP2, dest, displayName = "hello.txt.bz2")

        assertEquals("bzip2-content", File(dest, "hello.txt").readText())
    }

    @Test
    fun `XZ 单文件解压`() {
        val dir = temp.newFolder("xz")
        val archive = File(dir, "hello.txt.xz")
        ArchiveFixtures.writeCompressedStream(archive, CompressorStreamFactory.XZ, "xz-content".toByteArray())
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.XZ, dest, displayName = "hello.txt.xz")

        assertEquals("xz-content", File(dest, "hello.txt").readText())
    }

    @Test
    fun `tar_gz 先解 gz 再展开 tar`() {
        val dir = temp.newFolder("targz")
        val archive = File(dir, "data.tar.gz")
        ArchiveFixtures.writeTarGz(archive, mapOf("inside.txt" to "from-targz".toByteArray()))
        val dest = File(dir, "out")

        extract(archive, ArchiveFormat.GZIP, dest, displayName = "data.tar.gz")

        assertEquals("from-targz", File(dest, "inside.txt").readText())
    }

    // ---------- RAR ----------

    @Test
    fun `RAR4 与 RAR5 普通压缩包解压`() {
        val dir = temp.newFolder("rar")
        listOf("rar4.rar", "rar5.rar").forEach { name ->
            val archive = File(dir, name)
            ArchiveFixtures.copyResource("samples/rar/$name", archive)
            val dest = File(dir, "out-$name")
            extract(archive, ArchiveFormat.RAR, dest)

            val file1 = File(dest, "FILE1.TXT")
            val file2 = File(dest, "FILE2.TXT")
            assertTrue("$name 应解出 FILE1.TXT", file1.exists())
            assertTrue("$name 应解出 FILE2.TXT", file2.exists())
            assertEquals("$name FILE1.TXT 大小应为 7", 7L, file1.length())
            assertEquals("$name FILE2.TXT 大小应为 7", 7L, file2.length())
        }
    }

    @Test
    fun `加密 RAR4 与 RAR5 密码正确可解压 密码错误或缺失报错`() {
        val dir = temp.newFolder("rar-enc")
        listOf("rar4-encrypted-junrar.rar", "rar5-encrypted-junrar.rar").forEach { name ->
            val archive = File(dir, name)
            ArchiveFixtures.copyResource("samples/rar/$name", archive)

            val okDest = File(dir, "out-$name")
            extract(archive, ArchiveFormat.RAR, okDest, password = "junrar")
            val extracted = File(okDest, "file1.txt")
            assertTrue("$name 应解出 file1.txt", extracted.exists())
            assertTrue("$name 解出内容非空", extracted.length() > 0)

            val wrongDest = File(dir, "wrong-$name")
            try {
                extract(archive, ArchiveFormat.RAR, wrongDest, password = "not-the-password")
                fail("$name 错误密码应该抛异常")
            } catch (e: Exception) {
                assertTrue("$name $e", e.needsArchivePassword())
            }

            val noPwdDest = File(dir, "nopwd-$name")
            try {
                extract(archive, ArchiveFormat.RAR, noPwdDest, password = null)
                fail("$name 无密码应该抛异常")
            } catch (e: Exception) {
                assertTrue(name, e.needsArchivePassword())
            }
        }
    }

    @Test
    fun `RAR 分卷按 part 顺序分组`() {
        val names = listOf(
            "test-documents.part3.rar",
            "test-documents.part1.rar",
            "test-documents.part2.rar"
        )
        val groups = VolumeResolver.groupNames(names)
        assertEquals(1, groups.size)
        assertEquals("test-documents.rar", groups[0].displayName)
        assertEquals(
            listOf("test-documents.part1.rar", "test-documents.part2.rar", "test-documents.part3.rar"),
            groups[0].names
        )
    }

    @Test
    fun `RAR 分卷按顺序整理后可解压`() {
        val dir = temp.newFolder("rar-vol")
        val resourceNames = listOf(
            "samples/rar/volumes/test-documents.part1.rar",
            "samples/rar/volumes/test-documents.part2.rar",
            "samples/rar/volumes/test-documents.part3.rar"
        )
        val parts = resourceNames.mapIndexed { i, path ->
            File(dir, "test-documents.part${i + 1}.rar").also { ArchiveFixtures.copyResource(path, it) }
        }
        val groups = VolumeResolver.groupNames(parts.map { it.name })
        assertEquals(1, groups.size)
        assertEquals(parts.map { it.name }, groups[0].names)

        val prepared = prepareFiles(
            groups[0].names.map { File(dir, it) },
            ArchiveFormat.RAR,
            "test-documents.rar",
            File(dir, "work")
        )
        assertEquals(ArchiveFormat.RAR, prepared.format)
        assertEquals(3, prepared.volumeFiles.size)

        val dest = File(dir, "out")
        extract(prepared.file, ArchiveFormat.RAR, dest, displayName = "test-documents.rar", volumeFiles = prepared.volumeFiles)

        val files = dest.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertTrue("应解出 testTXT.txt 等文件：$files", files.contains("testTXT.txt"))
        assertEquals(49L, File(dest, "testTXT.txt").length())
    }

    @Test
    fun `RAR5 分卷按顺序整理后可解压`() {
        val dir = temp.newFolder("rar5-vol")
        val resourceNames = listOf(
            "samples/rar/volumes/stored.part1.rar",
            "samples/rar/volumes/stored.part2.rar",
            "samples/rar/volumes/stored.part3.rar"
        )
        val parts = resourceNames.mapIndexed { i, path ->
            File(dir, "stored.part${i + 1}.rar").also { ArchiveFixtures.copyResource(path, it) }
        }
        val groups = VolumeResolver.groupNames(parts.map { it.name })
        assertEquals(1, groups.size)
        assertEquals("stored.rar", groups[0].displayName)
        assertEquals(parts.map { it.name }, groups[0].names)

        val prepared = prepareFiles(
            groups[0].names.map { File(dir, it) },
            ArchiveFormat.RAR,
            "stored.rar",
            File(dir, "work")
        )
        assertEquals(ArchiveFormat.RAR, prepared.format)
        assertEquals(3, prepared.volumeFiles.size)

        val dest = File(dir, "out")
        extract(prepared.file, ArchiveFormat.RAR, dest, displayName = "stored.rar", volumeFiles = prepared.volumeFiles)
        assertTrue("应至少解出一个文件", dest.walkTopDown().any { it.isFile })
    }
}
