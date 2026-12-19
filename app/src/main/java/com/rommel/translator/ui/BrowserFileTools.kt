package com.rommel.translator.ui

import com.rommel.translator.archive.availableName
import com.rommel.translator.archive.copyOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

internal enum class ZipSpeed(val label: String, val level: CompressionLevel) {
    FAST("快速", CompressionLevel.FASTEST),
    NORMAL("标准", CompressionLevel.NORMAL),
    SMALL("高压缩", CompressionLevel.ULTRA)
}

internal fun validZipName(name: String) =
    name.isNotBlank() && name != "." && name != ".." && name.none { it in "/\\\u0000" }

/** 直接从文档流写入 ZIP。只跟踪当前路径的祖先，避免存储服务返回循环目录。 */
internal suspend fun writeSelectionZip(
    items: List<FileEntry>, speed: ZipSpeed, password: String, output: OutputStream,
    children: (FileEntry) -> List<FileEntry>, open: (FileEntry) -> InputStream,
    progress: (String) -> Unit = {}
) {
    require(items.isNotEmpty())
    val job = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    val parents = hashSetOf<String>()
    val secret = password.toCharArray()
    try {
        ZipOutputStream(output.buffered(), secret).use { zip ->
            fun append(entries: List<FileEntry>, prefix: String) {
                val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
                for (item in entries) {
                    job.ensureActive()
                    require(validZipName(item.name)) { "无法压缩文件名：${item.name}" }
                    val name = availableName(names, item.name, item.isDir)
                    names.add(name)
                    val path = prefix + name + if (item.isDir) "/" else ""
                    progress(path)
                    zip.putNextEntry(ZipParameters().apply {
                        fileNameInZip = path
                        compressionLevel = speed.level
                        if (item.modified > 0) lastModifiedFileTime = item.modified
                        if (item.size >= 0) entrySize = item.size
                        if (secret.isNotEmpty() && !item.isDir) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        }
                    })
                    if (!item.isDir) open(item).use { input ->
                        copyOutput(input, zip, item.size.takeIf { it >= 0 }, buffer) { job.ensureActive() }
                    }
                    zip.closeEntry()
                    if (item.isDir) {
                        check(parents.size < 64 && parents.add(item.docId)) { "文件夹层级过深或循环：$path" }
                        append(children(item), path)
                        parents.remove(item.docId)
                    }
                }
            }
            append(items, "")
            job.ensureActive()
        }
    } finally {
        secret.fill('\u0000')
    }
}

internal data class DuplicateGroup(val files: List<FileEntry>, val digest: String)

private suspend fun digest(item: FileEntry, open: (FileEntry) -> InputStream, buffer: ByteArray): String? {
    val job = currentCoroutineContext()
    job.ensureActive()
    val hash = MessageDigest.getInstance("SHA-256")
    var read = 0L
    try {
        open(item).use { input ->
            while (true) {
                job.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
                read += n
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return null // 单文件不可用时继续扫描当前目录的其他文件。
    }
    if (read != item.size) return null
    return Base64.getEncoder().encodeToString(hash.digest())
}

/** 只检查当前层。空文件不占空间，缺少修改时间时无法在删除前复核。 */
internal suspend fun findDuplicates(
    entries: List<FileEntry>, open: (FileEntry) -> InputStream
): List<DuplicateGroup> {
    val sizes = entries.filter { !it.isDir && it.size > 0 && it.modified > 0 }
        .distinctBy { it.docId }.groupBy { it.size }
    val buffer = ByteArray(128 * 1024)
    val result = mutableListOf<DuplicateGroup>()
    for (sameSize in sizes.values) {
        if (sameSize.size < 2) continue
        val groups = mutableMapOf<String, MutableList<FileEntry>>()
        for (entry in sameSize) {
            val hash = digest(entry, open, buffer) ?: continue
            groups.getOrPut(hash) { mutableListOf() }.add(entry)
        }
        for ((hash, files) in groups) if (files.size > 1) result.add(DuplicateGroup(files, hash))
    }
    return result.sortedByDescending { it.files.first().size * (it.files.size - 1) }
}

/** 每次删除前重读待删项和一份未选中的副本，连同名称、时间及大小一起核对。 */
internal suspend fun removeDuplicates(
    groups: List<DuplicateGroup>, selected: Set<String>,
    open: (FileEntry) -> InputStream, unchanged: (FileEntry) -> Boolean, delete: (FileEntry) -> Boolean
): Set<String> {
    val job = currentCoroutineContext()
    val removed = mutableSetOf<String>()
    val buffer = ByteArray(128 * 1024)
    for (group in groups) {
        val keep = group.files.firstOrNull { it.docId !in selected } ?: continue
        for (item in group.files) {
            if (item.docId !in selected) continue
            job.ensureActive()
            try {
                if (!unchanged(item) || !unchanged(keep)) continue
                if (digest(item, open, buffer) != group.digest || digest(keep, open, buffer) != group.digest) continue
                if (!unchanged(keep) || !unchanged(item)) continue
                job.ensureActive()
                if (delete(item)) removed.add(item.docId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 已撤销授权、文件丢失、无法读全等情况均留给用户重新检查。
            }
        }
    }
    return removed
}
