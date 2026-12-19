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

    /** 预览时原包尚未缓存。直写是否可用需启动时检查整个目录，不能因暂存空间不足误判直写。 */
    data class Preview(
        val count: Int, val output: Long, val staged: Long, val shared: Boolean, val direct: Boolean,
        private val unknownOutput: Boolean, private val unknownCache: Boolean
    ) {
        private fun label(bytes: Long, lowerBound: Boolean) = when {
            !lowerBound -> "约 ${size(bytes)}"
            bytes > 0 -> "至少 ${size(bytes)}"
            else -> "大小未知"
        }

        val outputLabel get() = label(output, unknownOutput)
        val stagedLabel get() = label(staged, unknownOutput || unknownCache)

        fun insufficient(phone: Long?, target: Long?): Boolean {
            val required = when {
                !direct -> staged
                shared -> output
                else -> 0L
            }
            return (phone != null && phone in 0 until required) ||
                (!shared && target != null && target in 0 until output)
        }
    }

    fun preview(
        info: ArchivePreview, selected: Collection<PreviewEntry>, cached: Long?,
        shared: Boolean, mayWriteDirectly: Boolean
    ): Preview {
        val entries = if (selected.isEmpty()) info else EntrySelection(selected.toList()).estimate()
        val cache = cached?.takeIf { it > 0 } ?: 0L
        val remaining = remainingNeeded(cache, entries.totalSize, shared, entries.largestFile)
        val staged = if (remaining > Long.MAX_VALUE - cache) Long.MAX_VALUE else cache + remaining
        return Preview(entries.totalCount, entries.totalSize, staged, shared,
            mayWriteDirectly && selected.isEmpty(), entries.hasUnknownSize, cache == 0L)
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

    fun outputAvailable(context: Context, tree: Uri): Long? {
        val id = volumeId(tree) ?: return null
        if (isPrimary(tree)) return context.cacheDir.usableSpace
        if (Build.VERSION.SDK_INT < 30) return null
        val storage = context.getSystemService(StorageManager::class.java) ?: return null
        val target = storage.storageVolumes.find { it.uuid.equals(id, true) }?.directory ?: return null
        return target.takeIf { it.canRead() }?.usableSpace
    }

    fun checkOutput(context: Context, tree: Uri, bytes: Long) {
        val free = outputAvailable(context, tree) ?: return
        problem(bytes, free, if (isPrimary(tree)) "手机存储" else "目标存储")?.let { error(it) }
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
