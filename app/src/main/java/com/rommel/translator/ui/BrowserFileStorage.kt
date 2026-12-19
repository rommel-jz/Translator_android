package com.rommel.translator.ui

import com.rommel.translator.storage.SafBrowser
import com.rommel.translator.storage.SafTree
import com.rommel.translator.storage.CopyPhase
import com.rommel.translator.storage.checkedWrite
import android.content.Context
import android.net.Uri
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.CleanupDocuments
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.TrackedFile
import com.rommel.translator.archive.availableName
import com.rommel.translator.watch.ManualZipOutputs
import com.rommel.translator.watch.WatchControl
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 文件工具的读写范围始终是当前授权树。 */
internal class BrowserFileStorage(
    private val context: Context, private val tree: Uri, private val parentId: String
) {
    private val resolver = context.contentResolver
    private fun children(id: String) = SafBrowser.listChildren(context, tree, id, requireComplete = true)
    private fun document(file: FileEntry) = SafBrowser.docUri(tree, file.docId)
    private fun open(file: FileEntry) = resolver.openInputStream(document(file))
        ?: error("无法读取：${file.name}")

    suspend fun compress(
        items: List<FileEntry>, requestedName: String, speed: ZipSpeed, password: String,
        progress: (CopyProgress) -> Unit = {}
    ): String {
        require(validZipName(requestedName))
        val docs = SafTree(context, tree)
        val existing = children(parentId)
        val byId = existing.associateBy { it.docId }
        val job = currentCoroutineContext()
        val inputs = items.map {
            job.ensureActive()
            it.requireCurrent(byId[it.docId]).requireCurrent(docs.entry(it.docId))
        }
        val names = existing.mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { it.name }
        val name = availableName(names, requestedName, false)
        job.ensureActive()
        val id = docs.createDocument(parentId, name, "application/zip")
        check(id.isNotBlank() && id !in byId && id != parentId &&
            docs.isDirectChild(parentId, id)) {
            "存储服务没有创建独立文件"
        }
        val target = docs.entry(id)
        check(target != null && target.docId == id && target.name !in names && !target.isDir && target.size <= 0L) {
            "无法核对新建的压缩包"
        }
        return ManualZipOutputs.writing(tree.authority, id) {
            checkedWrite(docs, target, progress = { phase, bytes, total ->
                progress(CopyProgress(phase, target.name, 0, bytes, total))
            }, onClosed = { saved ->
                runCatching {
                    val file = TrackedFile(document(saved).toString(), saved.name, saved.size, saved.modified)
                    WatchControl.noteManual(context, listOf(file))
                }
            }) { output ->
                val folders = linkedMapOf<String, List<FileEntry>>()
                writeSelectionZip(inputs, speed, password, output, children = { folder ->
                    docs.children(folder.docId).also { files ->
                        check(files.none { it.docId == id }) { "无法将压缩包写入自身" }
                        folders[folder.docId] = files
                    }
                }, open = ::open, progress = { path ->
                    progress(CopyProgress(CopyPhase.WRITE, path, 0))
                })
                progress(CopyProgress(CopyPhase.RECHECK, target.name, 0))
                val current = children(parentId).associateBy { it.docId }
                for (input in inputs) {
                    job.ensureActive()
                    input.requireCurrent(current[input.docId]).requireCurrent(docs.entry(input.docId))
                }
                for ((folder, before) in folders) {
                    job.ensureActive()
                    check(sameEntries(before, docs.children(folder))) { "压缩期间源目录已变化" }
                }
            }.name
        }
    }

    suspend fun scan() = findDuplicates(children(parentId), ::open)

    suspend fun remove(groups: List<DuplicateGroup>, ids: Set<String>): Set<String> {
        fun idle() = !ExtractStatus.state.value.running && !ManualCleanup.active.value && !ApkSession.busy.value
        fun unchanged(file: FileEntry): Boolean {
            val uri = document(file)
            return idle() && CleanupDocuments.snapshot(context, uri) ==
                TrackedFile(uri.toString(), file.name, file.size, file.modified)
        }
        return removeDuplicates(groups, ids, ::open, ::unchanged) {
            val uri = document(it)
            CleanupDocuments.supportsDelete(context, uri) && idle() && CleanupDocuments.delete(context, uri)
        }
    }
}
