package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File
import java.util.Locale

/** 准备、解码和写回分别检查。对于云端等未知容量，只核对本机缓存。 */
internal object StorageCheck {
    // 缓存先于写回释放。每复制完一个文件即释放它的暂存副本，最多同时保留一个文件的两份数据。
    fun remainingNeeded(cached: Long, expanded: Long, shared: Boolean, largestFile: Long = expanded): Long {
        if (!shared || largestFile <= cached) return expanded
        val extra = largestFile - cached
        return if (Long.MAX_VALUE - expanded < extra) Long.MAX_VALUE else expanded + extra
    }

    fun size(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
        bytes < 1024 * 1024 -> "${(bytes + 1023) / 1024} KB"
        else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
    }

    fun problem(needed: Long, free: Long, location: String): String? =
        if (free < 0 || needed <= free) null else
            "${location}空间不足，需要约 ${size(needed)}，可用 ${size(free)}，还差 ${size(needed - free)}。请释放空间或更换目录。"

    fun check(needed: Long, dir: File, location: String) {
        problem(needed, dir.usableSpace, location)?.let { error(it) }
    }

    private fun volumeId(tree: Uri): String? {
        if (tree.authority != "com.android.externalstorage.documents") return null
        return DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
    }

    fun isPrimary(tree: Uri) = volumeId(tree).equals("primary", ignoreCase = true)

    fun checkOutput(context: Context, tree: Uri, bytes: Long) {
        val id = volumeId(tree) ?: return
        if (isPrimary(tree)) {
            check(bytes, context.cacheDir, "手机存储")
        } else if (Build.VERSION.SDK_INT >= 30) {
            val storage = context.getSystemService(StorageManager::class.java) ?: return
            val target = storage.storageVolumes.find { it.uuid.equals(id, true) }?.directory ?: return
            if (target.canRead()) check(bytes, target, "目标存储")
        }
    }

    fun estimate(prepared: ArchivePreparer.Prepared, name: String, password: String?): Long? =
        estimateOutput(prepared, name, password)?.totalSize

    fun estimateOutput(prepared: ArchivePreparer.Prepared, name: String, password: String?): ArchivePreview? {
        // 不为估算再次解压压缩流或扫描整个 TAR 文件。
        if (prepared.format !in listOf(ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR)) return null
        if (prepared.format == ArchiveFormat.ZIP && prepared.volumeFiles.isEmpty() &&
            ArchiveExtractor.findZipLayout(prepared.file) == null) return null
        val preview = try {
            ArchivePreviewer.list(prepared.file, prepared.format, name, password, prepared.volumeFiles, 0)
        } catch (_: Exception) {
            return null // 密码、未知格式等错误由正式解码器报告。
        }
        return preview.takeUnless { it.hasUnknownSize }
    }
}
