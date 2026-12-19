package com.rommel.translator.ui

import com.rommel.translator.archive.availableName
import com.rommel.translator.archive.copyOutput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.rommel.translator.storage.CopyPhase
import com.rommel.translator.storage.DIRECTORY_MIME
import com.rommel.translator.storage.TreeDocuments
import com.rommel.translator.storage.checkedWrite

internal data class CopyProgress(
    val phase: CopyPhase, val path: String, val completed: Int, val bytes: Long = 0, val total: Long? = null
)

/** 每批粘贴保留目标列表，新建项按存储服务实际返回的名称和 ID 登记。 */
internal class PasteSession(
    private val docs: TreeDocuments,
    destination: String,
    private val progress: (CopyProgress) -> Unit = {}
) {
    private var completed = 0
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
            val mime = if (source.isDir) DIRECTORY_MIME else source.mime.ifBlank { "application/octet-stream" }
            val newId = docs.createDocument(id, name, mime)
            check(newId.isNotBlank() && newId !in protectedIds && created.add(newId) &&
                docs.isDirectChild(id, newId)) {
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
            copy(source, root, source.name)
            // 等全部子项复制完再统一核对，先完成的子目录此时也可能已经变化。
            if (snapshots.isNotEmpty()) progress(CopyProgress(CopyPhase.RECHECK, source.name, completed))
            for ((id, before) in snapshots) {
                currentCoroutineContext().ensureActive()
                check(sameEntries(before, docs.children(id))) { "复制期间源目录已变化" }
            }
        } finally {
            snapshots.clear()
        }
    }

    private suspend fun copy(source: FileEntry, folder: Folder, path: String) {
        val job = currentCoroutineContext()
        job.ensureActive()
        progress(CopyProgress(CopyPhase.PREPARE, path, completed))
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
                for (child in before) copy(child, target, "$path/${child.name}")
            } finally {
                parents.remove(source.docId)
            }
            return
        }

        val total = source.size.takeIf { it >= 0 }
        docs.input(source.docId).use { input ->
            job.ensureActive()
            val target = folder.create(source)
            checkedWrite(docs, target, progress = { phase, bytes, length ->
                progress(CopyProgress(phase, path, completed, bytes, length))
            }, buffer = buffer) { output ->
                progress(CopyProgress(CopyPhase.WRITE, path, completed, total = total))
                copyOutput(input, output, total, buffer) { bytes ->
                    job.ensureActive()
                    progress(CopyProgress(CopyPhase.WRITE, path, completed, bytes, total))
                }
            }
            source.requireCurrent(docs.entry(source.docId))
            completed++
        }
    }
}
