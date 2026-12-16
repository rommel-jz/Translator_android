package com.rommel.translator.archive

import com.github.junrar.Junrar
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream as Zip4jInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

/**
 * 解压分发器：按嗅探出的格式调用对应引擎，把内容解到本地目录。
 * 所有输出路径都经过 canonicalPath 校验，防止目录穿越（Zip Slip）。
 */
object ArchiveExtractor {

    fun extract(
        archive: File,
        format: ArchiveFormat,
        displayName: String,
        password: String?,
        destDir: File,
        onProgress: (percent: Int, currentFile: String) -> Unit
    ) {
        destDir.mkdirs()
        when (format) {
            ArchiveFormat.ZIP -> extractZip(archive, password, destDir, onProgress)
            ArchiveFormat.SEVEN_Z -> extract7z(archive, password, destDir, onProgress)
            ArchiveFormat.RAR -> extractRar(archive, password, destDir, onProgress)
            ArchiveFormat.TAR -> extractTar(archive, destDir, onProgress)
            ArchiveFormat.GZIP, ArchiveFormat.BZIP2, ArchiveFormat.XZ ->
                extractStreamArchive(archive, displayName, destDir, onProgress)
            ArchiveFormat.UNKNOWN -> throw IllegalStateException("无法识别的压缩格式")
        }
    }

    private fun extractZip(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        try {
            extractZipByCentralDirectory(archive, password, destDir, onProgress)
        } catch (e: Exception) {
            val lower = (e.message ?: "").lowercase()
            // 密码问题不重试，直接报错
            if (lower.contains("password") || lower.contains("密码")) throw e
            // 中央目录损坏/偏移异常时，回退到流式解压（按本地文件头顺序读取）
            destDir.deleteRecursively()
            destDir.mkdirs()
            extractZipStreaming(archive, password, destDir, onProgress)
        }
    }

    private fun extractZipByCentralDirectory(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val zipFile = ZipFile(archive)
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (zipFile.isEncrypted) {
            if (pwd == null) throw IllegalStateException("压缩包已加密，请输入密码")
            zipFile.setPassword(pwd.toCharArray())
        }
        val headers = zipFile.fileHeaders
        val total = headers.size.coerceAtLeast(1)
        headers.forEachIndexed { i, header ->
            val target = safeResolve(destDir, header.fileName)
            if (target != null) {
                if (header.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    zipFile.extractFile(header, destDir.absolutePath)
                }
            }
            onProgress((i + 1) * 100 / total, header.fileName)
        }
    }

    /** 流式解压：按本地文件头顺序读取，不依赖中央目录，兼容中央目录损坏/偏移异常的 ZIP */
    private fun extractZipStreaming(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val length = archive.length().coerceAtLeast(1L)
        val pwd = password?.takeIf { it.isNotEmpty() }?.toCharArray()
        val counting = CountingFileInputStream(archive)
        Zip4jInputStream(counting, pwd).use { zis ->
            while (true) {
                val header = zis.nextEntry ?: break
                val name = header.fileName
                val target = safeResolve(destDir, name)
                if (target != null) {
                    if (header.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val p = (counting.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, name)
            }
        }
        onProgress(100, "")
    }

    private class CountingFileInputStream(file: File) : FileInputStream(file) {
        var bytesRead: Long = 0
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }

    private fun extract7z(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val builder = SevenZFile.builder().setFile(archive)
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (pwd != null) builder.setPassword(pwd.toCharArray())

        builder.get().use { sz ->
            val total = sz.entries.toList().size.coerceAtLeast(1)
            var i = 0
            while (true) {
                val entry = sz.nextEntry ?: break
                val target = safeResolve(destDir, entry.name)
                if (target != null) {
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = sz.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                i++
                onProgress((i * 100 / total).coerceIn(0, 100), entry.name)
            }
        }
    }

    private fun extractRar(
        archive: File,
        password: String?,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (pwd != null) {
            Junrar.extract(archive, destDir, pwd)
        } else {
            Junrar.extract(archive, destDir)
        }
        onProgress(100, "")
    }

    private fun extractTar(
        archive: File,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val length = archive.length().coerceAtLeast(1L)
        TarArchiveInputStream(BufferedInputStream(archive.inputStream())).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                // 跳过符号链接/硬链接，避免解压到目录外
                if (!entry.isSymbolicLink && !entry.isLink) {
                    val target = safeResolve(destDir, entry.name)
                    if (target != null) {
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().buffered().use { out -> tar.copyTo(out) }
                        }
                    }
                }
                val p = (tar.bytesRead * 100 / length).toInt().coerceIn(0, 99)
                onProgress(p, entry.name)
            }
        }
        onProgress(100, "")
    }

    private fun extractStreamArchive(
        archive: File,
        displayName: String,
        destDir: File,
        onProgress: (Int, String) -> Unit
    ) {
        val inner = File(archive.parentFile ?: destDir, "stream_inner.tmp")
        if (inner.exists()) inner.delete()
        try {
            CompressorStreamFactory()
                .createCompressorInputStream(BufferedInputStream(archive.inputStream()))
                .use { cin ->
                    inner.outputStream().buffered().use { out -> cin.copyTo(out) }
                }
            onProgress(50, displayName)

            val innerFormat = ArchivePreparer.sniffFormat(inner)
            if (innerFormat == ArchiveFormat.TAR) {
                extractTar(inner, destDir, onProgress)
            } else {
                val name = VolumeResolver.baseName(displayName)
                val outFile = safeResolve(destDir, name)
                    ?: throw IllegalStateException("非法文件名：$name")
                outFile.parentFile?.mkdirs()
                inner.copyTo(outFile, overwrite = true)
                onProgress(100, name)
            }
        } finally {
            inner.delete()
        }
    }

    /** 把条目路径安全地解析到 destDir 内；越界则返回 null */
    fun safeResolve(destDir: File, entryName: String): File? {
        if (entryName.isBlank()) return null
        val normalized = entryName.replace('\\', '/').trimStart('/')
        val root = destDir.canonicalFile
        val target = File(root, normalized).canonicalFile
        val rootPath = root.path
        val targetPath = target.path
        return if (targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            target
        } else {
            null
        }
    }
}
