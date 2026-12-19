package com.rommel.translator.archive

import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import com.github.junrar.volume.FileVolume
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.Closeable
import java.io.File
import java.util.zip.CRC32

/**
 * 密码探测：只读取一个加密条目来验证密码是否正确，不做完整解压，
 * 因此比“每次密码都完整解压一次”快很多。
 */
internal class ArchiveProbe(
    private val archive: File,
    private val format: ArchiveFormat,
    private val volumeFiles: List<File>
) : Closeable {

    private var zipFile: ZipFile? = null
    private var zipHeader: net.lingala.zip4j.model.FileHeader? = null
    private val zipEncrypted: Boolean

    init {
        var encrypted = false
        if (format == ArchiveFormat.ZIP) {
            try {
                // 普通 ZIP 逐条检查目录，避免正式解压前就把数万个文件头载入内存。
                if (volumeFiles.size > 1 || needsZipReader()) {
                    val zf = ZipFile(archive)
                    zipFile = zf
                    val files = zf.fileHeaders.filter { !it.isDirectory }
                    encrypted = files.any { it.isEncrypted }
                    zipHeader = files.firstOrNull { it.isEncrypted } ?: files.firstOrNull()
                }
            } catch (_: Exception) {
                // 压缩包损坏时无法探测，按未加密处理，交给正式解压报错
            }
        }
        zipEncrypted = encrypted
    }

    private fun needsZipReader(): Boolean {
        val layout = ArchiveExtractor.findZipLayout(archive) ?: return false
        var encrypted = false
        ZipCentralDirectory.visit(archive, layout) { entry ->
            encrypted = !entry.isDirectory && entry.encrypted
            !encrypted
        }
        return encrypted
    }

    /** 压缩包是否加密；探测失败时按未加密处理，避免无意义地尝试全部密码 */
    fun isEncrypted(): Boolean = when (format) {
        ArchiveFormat.ZIP -> zipEncrypted
        ArchiveFormat.RAR -> rarEncrypted()
        ArchiveFormat.SEVEN_Z -> sevenZEncrypted()
        else -> false
    }

    /** 密码是否能解开一个加密条目（ZIP 会校验 CRC，RAR 同时校验 CRC，7z 读取数据并校验） */
    fun accepts(password: String): Boolean = when (format) {
        ArchiveFormat.ZIP -> acceptsZip(password)
        ArchiveFormat.RAR -> acceptsRar(password)
        ArchiveFormat.SEVEN_Z -> accepts7z(password)
        else -> false
    }

    override fun close() {
        try {
            zipFile?.close()
        } catch (_: Exception) {
        }
        zipFile = null
        zipHeader = null
    }

    // ---------- ZIP ----------

    private fun acceptsZip(password: String): Boolean {
        val zf = zipFile ?: return false
        val header = zipHeader ?: return false
        if (!header.isEncrypted) return false
        return try {
            zf.setPassword(password.toCharArray())
            zf.getInputStream(header).use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---------- RAR ----------

    private fun rarEncrypted(): Boolean {
        return try {
            openRar(password = null).use { ar ->
                ar.isEncrypted || ar.isPasswordProtected() ||
                    ar.fileHeaders.any { !it.isDirectory && it.isEncrypted }
            }
        } catch (e: Exception) {
            val msg = (e.message ?: "").lowercase()
            msg.contains("password") || msg.contains("encrypt") || msg.contains("密码")
        }
    }

    private fun acceptsRar(password: String): Boolean {
        val ar = try {
            openRar(password)
        } catch (_: Exception) {
            return false
        }
        return try {
            ar.use { archiveObj ->
                val files = archiveObj.fileHeaders.filter { !it.isDirectory }
                val target = files.firstOrNull { it.isEncrypted } ?: files.firstOrNull() ?: return false
                if (!target.isEncrypted && !archiveObj.isEncrypted && !archiveObj.isPasswordProtected()) {
                    return false
                }
                readRarHeader(archiveObj, target)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readRarHeader(ar: Archive, header: FileHeader): Boolean {
        val crc = CRC32()
        ar.getInputStream(header).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
            }
        }
        if (header.hasFileCrc()) {
            val expected = header.fileCRC.toLong() and 0xFFFFFFFFL
            if (crc.value != expected) return false
        }
        return true
    }

    private fun openRar(password: String?): Archive {
        return if (volumeFiles.size > 1) {
            val manager = OrderedVolumeManager(volumeFiles)
            if (password != null) Archive(manager, null, password) else Archive(manager, null, null)
        } else {
            if (password != null) Archive(archive, null, password) else Archive(archive, null, null)
        }
    }

    private class OrderedVolumeManager(private val files: List<File>) : VolumeManager {
        private var nextIndex = 0
        override fun nextVolume(archive: Archive, lastVolume: Volume?): Volume? {
            if (nextIndex >= files.size) return null
            return FileVolume(archive, files[nextIndex++])
        }
    }

    // ---------- 7Z ----------

    private fun sevenZEncrypted(): Boolean {
        return try {
            SevenZFile.builder().setMaxMemoryLimitKb(decoderMemoryLimitKiB).setFile(archive).get().use { sz ->
                val entry = sz.entries.firstOrNull { !it.isDirectory } ?: return false
                sz.getInputStream(entry).use { ins ->
                    val buf = ByteArray(4096)
                    ins.read(buf)
                }
            }
            false
        } catch (e: Exception) {
            val msg = (e.message ?: "").lowercase()
            msg.contains("password") || msg.contains("encrypt") || msg.contains("cipher") ||
                e.javaClass.simpleName.contains("Password")
        }
    }

    private fun accepts7z(password: String): Boolean {
        return try {
            SevenZFile.builder().setMaxMemoryLimitKb(decoderMemoryLimitKiB)
                .setFile(archive)
                .setPassword(password.toCharArray())
                .get()
                .use { sz ->
                    val entry = sz.entries.firstOrNull { !it.isDirectory } ?: return false
                    sz.getInputStream(entry).use { ins ->
                        val buf = ByteArray(64 * 1024)
                        while (ins.read(buf) >= 0) {
                            // 读完整条目以触发 CRC 校验
                        }
                    }
                    true
                }
        } catch (_: Exception) {
            false
        }
    }
}
