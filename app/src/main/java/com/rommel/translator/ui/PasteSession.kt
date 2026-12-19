package com.rommel.translator.ui

import com.rommel.translator.archive.availableName
import com.rommel.translator.archive.copyOutput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

internal interface PasteDocuments {
    fun entry(id: String): FileEntry?
    fun children(id: String): List<FileEntry>
    fun existing(id: String): List<FileEntry> = children(id)
    fun isChild(source: String, destination: String): Boolean
    fun create(parent: String, name: String, source: FileEntry): String
    fun input(id: String): InputStream
    fun output(id: String): OutputStream
    fun removeFile(id: String): Boolean
}

/** 每批粘贴只读一次目标列表，新建项按存储服务实际返回的名称和 ID 登记。 */
internal class PasteSession(private val docs: PasteDocuments, destination: String) {
    private val created = hashSetOf<String>()
    private val parents = hashSetOf<String>()
    private val snapshots = linkedMapOf<String, List<FileEntry>>()
    private val protectedIds = hashSetOf(destination)
    private val root by lazy { Folder(destination) }
    private val buffer = ByteArray(64 * 1024)

    private inner class Folder(val id: String) {
        private val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)

        init {
            for (item in docs.existing(id)) {
                names.add(item.name)
                protectedIds.add(item.docId)
            }
        }

        fun create(source: FileEntry): FileEntry {
            check(validZipName(source.name)) { "文件名无效" }
            val name = availableName(names, source.name, source.isDir)
            val newId = docs.create(id, name, source)
            check(newId.isNotBlank() && newId !in protectedIds && created.add(newId) &&
                (docs.isChild(id, newId) || docs.existing(id).any { it.docId == newId })) {
                "存储服务没有创建独立副本"
            }
            val actual = docs.entry(newId)
            check(actual != null && actual.docId == newId && actual.isDir == source.isDir &&
                (actual.isDir || actual.size <= 0L) && names.add(actual.name)) { "无法核对新建的副本" }
            return actual
        }
    }

    suspend fun paste(item: FileEntry) {
        currentCoroutineContext().ensureActive()
        val source = item.requireCurrent(docs.entry(item.docId))
        if (source.isDir) {
            check(source.docId != root.id && !docs.isChild(source.docId, root.id)) { "不能复制到自身或子文件夹" }
        }
        protectedIds.add(source.docId)
        try {
            copy(source, root)
            // 等全部子项复制完再统一核对，先完成的子目录此时也可能已经变化。
            for ((id, before) in snapshots) {
                currentCoroutineContext().ensureActive()
                check(sameEntries(before, docs.children(id))) { "复制期间源目录已变化" }
            }
        } finally {
            snapshots.clear()
        }
    }

    private suspend fun copy(source: FileEntry, folder: Folder) {
        val job = currentCoroutineContext()
        job.ensureActive()
        check(source.docId !in created) { "不能复制到自身或子文件夹" }
        if (source.isDir) {
            check(parents.size < 64 && parents.add(source.docId)) { "文件夹层级过深或循环" }
            try {
                val before = docs.children(source.docId)
                snapshots[source.docId] = before
                before.mapTo(protectedIds) { it.docId }
                job.ensureActive()
                val target = Folder(folder.create(source).docId)
                // 失败时绝不删除目录，其他应用可能已在其中创建了文件。
                for (child in before) copy(child, target)
            } finally {
                parents.remove(source.docId)
            }
            return
        }

        val crc = CRC32()
        var written = 0L
        docs.input(source.docId).use { input ->
            job.ensureActive()
            val target = folder.create(source)
            check(docs.entry(target.docId) == target) { "写入前副本已变化" }
            try {
                docs.output(target.docId).use { output ->
                    copyOutput(input, CheckedOutputStream(output, crc), source.size.takeIf { it >= 0 }, buffer) {
                        written = it
                        job.ensureActive()
                    }
                }
            } catch (error: Exception) {
                // 只撤回写入中失败且仍能核对的普通文件，读回核对阶段不再删除任何副本。
                runCatching {
                    val current = docs.entry(target.docId)
                    if (current != null && current.sameFile(target) && current.size == written &&
                        (written > 0 || current == target) && matchesBytes(current, written, crc.value) &&
                        docs.entry(current.docId) == current) {
                        docs.removeFile(current.docId)
                    }
                }
                throw error
            }
            job.ensureActive()
            val saved = docs.entry(target.docId)
            check(saved != null && saved.sameFile(target) && (saved.size < 0 || saved.size == written) &&
                matchesBytes(saved, written, crc.value) { job.ensureActive() } && docs.entry(saved.docId) == saved) {
                "副本写入不完整或已变化"
            }
            source.requireCurrent(docs.entry(source.docId))
        }
    }

    private fun FileEntry.sameFile(other: FileEntry) =
        !isDir && docId == other.docId && name == other.name && mime == other.mime

    private fun matchesBytes(file: FileEntry, size: Long, expectedCrc: Long, checkActive: () -> Unit = {}): Boolean {
        val crc = CRC32()
        var count = 0L
        docs.input(file.docId).use { input ->
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0 || n > size - count) return false
                crc.update(buffer, 0, n)
                count += n
            }
        }
        return count == size && crc.value == expectedCrc
    }
}
