package com.rommel.translator.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.CleanupDocuments
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.TrackedFile
import com.rommel.translator.archive.availableName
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

    suspend fun compress(items: List<FileEntry>, requestedName: String, speed: ZipSpeed, password: String): String {
        require(validZipName(requestedName))
        val existing = children(parentId)
        val byId = existing.associateBy { it.docId }
        val inputs = items.map { item ->
            val latest = byId[item.docId]
            check(latest != null && latest.name == item.name && latest.isDir == item.isDir &&
                latest.modified == item.modified && latest.size.coerceAtLeast(0L) == item.size) {
                "文件已变化，请重新选择：${item.name}"
            }
            latest
        }
        val names = existing.mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { it.name }
        val name = availableName(names, requestedName, false)
        val parent = SafBrowser.docUri(tree, parentId)
        currentCoroutineContext().ensureActive()
        val target = DocumentsContract.createDocument(resolver, parent, "application/zip", name)
            ?: error("无法创建：$name")
        val id = DocumentsContract.getDocumentId(target)
        check(id !in byId && id != parentId) { "存储服务没有创建独立文件" }
        try {
            val stream = resolver.openOutputStream(target, "wt") ?: error("无法写入：$name")
            stream.use { output ->
                writeSelectionZip(inputs, speed, password, output, children = { folder ->
                    children(folder.docId).also { files ->
                        check(files.none { it.docId == id }) { "无法将压缩包写入自身" }
                    }
                }, open = ::open)
            }
        } catch (e: Exception) {
            // 不触碰任何源文档，仅撤回本次刚创建的压缩包。
            CleanupDocuments.delete(context, target)
            throw e
        }
        val saved = CleanupDocuments.snapshot(context, target)
        // 自己打包生成的 ZIP 不应被下载监听再次解压或触发自动删除。
        if (saved != null) runCatching { WatchControl.noteManual(context, listOf(saved)) }
        return saved?.name ?: name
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
