package com.rommel.translator.archive

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.ByteArrayOutputStream
import java.io.File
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

    /** 用 Commons Compress 生成 7Z */
    fun write7z(file: File, entries: Map<String, ByteArray>) {
        file.parentFile?.mkdirs()
        SevenZOutputFile(file).use { out ->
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
            CompressorStreamFactory()
                .createCompressorOutputStream(compressorName, os)
                .use { it.write(data) }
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

    /** 读取 classpath 测试资源为临时文件 */
    fun copyResource(resourcePath: String, dest: File) {
        val stream = requireNotNull(ArchiveFixtures::class.java.classLoader?.getResourceAsStream(resourcePath)) {
            "找不到测试资源：$resourcePath"
        }
        dest.parentFile?.mkdirs()
        stream.use { ins -> dest.outputStream().use { ins.copyTo(it) } }
    }
}
