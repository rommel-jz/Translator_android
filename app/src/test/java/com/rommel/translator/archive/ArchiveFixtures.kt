package com.rommel.translator.archive

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 测试用压缩包生成工具：所有文件都写到调用方传入的临时目录中，
 * 不依赖外部命令，也不会在仓库或用户目录留下样本文件。
 */
object ArchiveFixtures {

    /** 用 JDK 生成普通 ZIP（支持子目录条目） */
    fun writeZip(file: File, entries: Map<String, ByteArray>) {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream().buffered()).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
    }

    /** 用 zip4j 生成加密 ZIP（AES 或传统 ZipCrypto） */
    fun writeEncryptedZip(
        file: File,
        entryName: String,
        data: ByteArray,
        password: String,
        aes: Boolean = true
    ) {
        file.parentFile?.mkdirs()
        val src = File(file.parentFile, "enc_src_${System.nanoTime()}")
        src.writeBytes(data)
        try {
            val params = ZipParameters().apply {
                setFileNameInZip(entryName)
                setEncryptFiles(true)
                setEncryptionMethod(if (aes) EncryptionMethod.AES else EncryptionMethod.ZIP_STANDARD)
            }
            ZipFile(file).apply { setPassword(password.toCharArray()) }.addFile(src, params)
        } finally {
            src.delete()
        }
    }

    /** 用 zip4j 生成分卷 ZIP（输出 split.z01 / split.z02 / ... / split.zip） */
    fun writeSplitZip(file: File, entries: Map<String, ByteArray>, splitLength: Long) {
        file.parentFile?.mkdirs()
        val srcDir = File(file.parentFile, "split_src_${System.nanoTime()}").apply { mkdirs() }
        try {
            val files = entries.map { (name, data) ->
                File(srcDir, name).apply {
                    parentFile?.mkdirs()
                    writeBytes(data)
                }
            }
            val params = ZipParameters().apply {
                setCompressionMethod(CompressionMethod.STORE)
            }
            ZipFile(file).createSplitZipFile(files, params, true, splitLength)
        } finally {
            srcDir.deleteRecursively()
        }
    }

    // 默认 XZ 编码器的工作区超过小堆预算。只调整测试样本的编码参数，解码仍走应用原路径。
    private val smallHeap = Runtime.getRuntime().maxMemory() < 128L * 1024 * 1024

    /** 用 Commons Compress 生成 7Z */
    fun write7z(file: File, entries: Map<String, ByteArray>, dictionarySize: Int? = if (smallHeap) 256 * 1024 else null) {
        file.parentFile?.mkdirs()
        SevenZOutputFile(file).use { out ->
            if (dictionarySize != null) {
                out.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, dictionarySize)))
            }
            entries.forEach { (name, data) ->
                val entry = SevenZArchiveEntry().apply {
                    setName(name)
                    setSize(data.size.toLong())
                }
                out.putArchiveEntry(entry)
                out.write(data)
                out.closeArchiveEntry()
            }
        }
    }

    /** 用 Commons Compress 生成 TAR */
    fun writeTar(file: File, entries: Map<String, ByteArray>) {
        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { os ->
            TarArchiveOutputStream(os).use { out ->
                entries.forEach { (name, data) ->
                    val entry = TarArchiveEntry(name).apply {
                        size = data.size.toLong()
                    }
                    out.putArchiveEntry(entry)
                    out.write(data)
                    out.closeArchiveEntry()
                }
            }
        }
    }

    /** 生成 tar.gz（TAR 再 GZIP 压缩） */
    fun writeTarGz(file: File, entries: Map<String, ByteArray>) {
        val tmpTar = File(file.parentFile, "tmp_${System.nanoTime()}.tar")
        try {
            writeTar(tmpTar, entries)
            file.parentFile?.mkdirs()
            file.outputStream().buffered().use { os ->
                CompressorStreamFactory()
                    .createCompressorOutputStream(CompressorStreamFactory.GZIP, os)
                    .use { it.write(tmpTar.readBytes()) }
            }
        } finally {
            tmpTar.delete()
        }
    }

    /** 生成单文件压缩流（Gzip / Bzip2 / XZ） */
    fun writeCompressedStream(file: File, compressorName: String, data: ByteArray) {
        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { os ->
            val stream = if (smallHeap && compressorName == CompressorStreamFactory.XZ) {
                XZCompressorOutputStream(os, 0)
            } else CompressorStreamFactory().createCompressorOutputStream(compressorName, os)
            stream.use { it.write(data) }
        }
    }

    /** 把源文件的字节切分成数字分卷：out.001、out.002 ... */
    fun splitToNumberedVolumes(source: File, basePath: String, chunkSize: Int): List<File> {
        val bytes = source.readBytes()
        val parts = ArrayList<File>()
        var offset = 0
        var index = 1
        while (offset < bytes.size) {
            val end = minOf(offset + chunkSize, bytes.size)
            val part = File("$basePath.${index.toString().padStart(3, '0')}")
            part.writeBytes(bytes.copyOfRange(offset, end))
            parts.add(part)
            offset = end
            index++
        }
        return parts
    }

    /** 生成“前缀数据 + ZIP”伪装包（例如 MP4 末尾拼接 ZIP） */
    fun writePrefixedZip(file: File, prefix: ByteArray, zipEntries: Map<String, ByteArray>) {
        val tmpZip = File(file.parentFile, "tmp_${System.nanoTime()}.zip")
        try {
            writeZip(tmpZip, zipEntries)
            file.parentFile?.mkdirs()
            file.outputStream().buffered().use { out ->
                out.write(prefix)
                out.write(tmpZip.readBytes())
            }
        } finally {
            tmpZip.delete()
        }
    }

    /** 把任意内容文件前拼接 prefix 生成伪装包（如 SFX / 视频 + 7z） */
    fun writePrefixedFile(file: File, prefix: ByteArray, content: File) {
        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { out ->
            out.write(prefix)
            content.inputStream().use { it.copyTo(out) }
        }
    }

    /**
     * 生成“前缀数据 + ZIP64（XZ 压缩方法 95）”伪装包，
     * 普通 EOCD 的 32 位字段不是 0xFFFFFFFF 哨兵值（与真实样本 AZ.7z 的结构一致）。
     */
    fun writeXzZip64Prefixed(file: File, prefix: ByteArray, entryName: String, data: ByteArray) {
        val compressed = ByteArrayOutputStream().also { bos ->
            XZCompressorOutputStream(bos, if (smallHeap) 0 else 6).use { it.write(data) }
        }.toByteArray()
        val nameBytes = entryName.toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(data) }.value
        val flags = 0x0800 // UTF-8 文件名
        fun u16(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte()
        )
        fun u32(v: Long) = byteArrayOf(
            (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte()
        )
        fun u64(v: Long) = ByteArray(8) { i -> ((v ushr (8 * i)) and 0xFF).toByte() }

        val zip = ByteArrayOutputStream()
        // 本地文件头（方法 95 = XZ）
        zip.write(u32(0x04034b50L)); zip.write(u16(45)); zip.write(u16(flags)); zip.write(u16(95))
        zip.write(u16(0)); zip.write(u16(0)); zip.write(u32(crc))
        zip.write(u32(compressed.size.toLong())); zip.write(u32(data.size.toLong()))
        zip.write(u16(nameBytes.size)); zip.write(u16(0))
        zip.write(nameBytes); zip.write(compressed)
        val cdOffset = zip.size().toLong()
        // 中央目录
        zip.write(u32(0x02014b50L)); zip.write(u16(45)); zip.write(u16(45)); zip.write(u16(flags))
        zip.write(u16(95)); zip.write(u16(0)); zip.write(u16(0)); zip.write(u32(crc))
        zip.write(u32(compressed.size.toLong())); zip.write(u32(data.size.toLong()))
        zip.write(u16(nameBytes.size)); zip.write(u16(0)); zip.write(u16(0))
        zip.write(u16(0)); zip.write(u16(0)); zip.write(u32(0)); zip.write(u32(0))
        zip.write(nameBytes)
        val cdSize = zip.size().toLong() - cdOffset
        // ZIP64 EOCD record（56 字节）
        val z64EocdOffset = zip.size().toLong()
        zip.write(u32(0x06064b50L)); zip.write(u64(44)); zip.write(u16(45)); zip.write(u16(45))
        zip.write(u32(0)); zip.write(u32(0)); zip.write(u64(1)); zip.write(u64(1))
        zip.write(u64(cdSize)); zip.write(u64(cdOffset))
        // ZIP64 EOCD locator（20 字节）
        zip.write(u32(0x07064b50L)); zip.write(u32(0)); zip.write(u64(z64EocdOffset)); zip.write(u32(1))
        // 普通 EOCD：字段不使用 0xFFFFFFFF 哨兵
        zip.write(u32(0x06054b50L)); zip.write(u16(0)); zip.write(u16(0))
        zip.write(u16(1)); zip.write(u16(1)); zip.write(u32(cdSize))
        zip.write(u32(cdOffset)); zip.write(u16(0))

        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { out ->
            out.write(prefix)
            out.write(zip.toByteArray())
        }
    }

    /** 读取 classpath 测试资源为临时文件 */
    fun copyResource(resourcePath: String, dest: File) {
        val stream = requireNotNull(ArchiveFixtures::class.java.classLoader?.getResourceAsStream(resourcePath)) {
            "找不到测试资源：$resourcePath"
        }
        dest.parentFile?.mkdirs()
        stream.use { ins -> dest.outputStream().use { ins.copyTo(it) } }
    }

    /**
     * 生成使用 ZIP 方法 14（LZMA）的小型 ZIP（由 Python zipfile.ZIP_LZMA 生成），
     * 条目 a.txt 内容为 "hello lzma zip " 重复 20 次（300 字节）。
     */
    fun writeLzmaZip(file: File) {
        val b64 = "UEsDBD8AAgAOAJYTk10HsNfQJgAAACwBAAAFAAAAYS50eHQJBAUAXQAAgAAANBlJ7o3pFIpq" +
            "pda2uXnebjNjSwII2///+lZAAFBLAQI/Az8AAgAOAJYTk10HsNfQJgAAACwBAAAFAAAAAAAA" +
            "AAAAAACAAQAAAABhLnR4dFBLBQYAAAAAAQABADMAAABJAAAAAAA="
        file.parentFile?.mkdirs()
        file.writeBytes(Base64.getDecoder().decode(b64))
    }
}
