package com.rommel.translator.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 选择仅对当前目录有效。使用文档 ID，避免同名文件、排序或刷新导致操作错位。 */
internal data class FileSelection(val ids: Set<String> = emptySet()) {
    fun toggle(id: String) = FileSelection(if (id in ids) ids - id else ids + id)

    fun items(entries: List<FileEntry>) = entries.filter { it.docId in ids }

    fun toggleAll(entries: List<FileEntry>) =
        if (entries.all { it.docId in ids }) FileSelection()
        else FileSelection(entries.mapTo(mutableSetOf()) { it.docId })
}

internal fun shareMime(items: List<FileEntry>): String? {
    if (items.isEmpty() || items.any { it.isDir }) return null
    return items.map { it.mime.ifBlank { "application/octet-stream" } }.distinct().singleOrNull() ?: "*/*"
}

internal fun canPaste(items: List<FileEntry>, pathIds: List<String>): Boolean =
    items.none { it.isDir && it.docId in pathIds }

/** 即使批次被取消，也能从剪贴板移除已成功处理的项目。 */
internal class FileBatch(private val items: List<FileEntry>) {
    private val completed = mutableSetOf<String>()
    val completedCount get() = completed.size
    var firstError: String? = null
        private set

    fun remaining(clipboard: List<FileEntry>) = clipboard.filterNot { it.docId in completed }

    suspend fun process(operation: suspend (FileEntry) -> Unit) {
        for (item in items) {
            currentCoroutineContext().ensureActive()
            try {
                operation(item)
                completed.add(item.docId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (firstError == null) firstError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}
