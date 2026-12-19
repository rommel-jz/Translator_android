package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.VolumeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

typealias FileEntry = com.rommel.translator.storage.FileEntry

/** 本地存储的文档 ID 可能就是路径。执行前逐项复查，防止同一路径已换成其他文件。 */
internal fun FileEntry.requireCurrent(actual: FileEntry?): FileEntry {
    check(actual != null) { "无法核对文件，可能已移动或授权已失效，请刷新后重新选择" }
    // 目录大小没有可比性。列表中未知的文件大小显示为 0，严格查询时用 -1 表示。
    check(actual.docId == docId && actual.name == name && actual.mime == mime && actual.isDir == isDir &&
        actual.modified == modified && (isDir || actual.size.coerceAtLeast(0L) == size.coerceAtLeast(0L))) {
        "文件或文件夹已变化，请刷新后重新选择"
    }
    return actual
}

/** 允许目录返回顺序变化，重复文档 ID 无法可靠核对。 */
internal fun sameEntries(before: List<FileEntry>, after: List<FileEntry>): Boolean {
    if (before.size != after.size) return false
    val remaining = before.associateByTo(hashMapOf()) { it.docId }
    return remaining.size == before.size && after.all { remaining.remove(it.docId) == it }
}

/** 文件徽标沿用分卷识别规则。无法凭名称判断的格式由文件页的内容探测补充。 */
internal fun FileEntry.archiveBadge(): String? =
    if (isDir) null else VolumeResolver.formatFromName(name).takeUnless { it == ArchiveFormat.UNKNOWN }?.label

internal enum class BrowserSort(val label: String, val description: String) {
    NAME("名称 ↑", "名称升序"),
    TIME("时间 ↓", "最近修改优先"),
    SIZE("大小 ↓", "大文件优先");

    val order: Comparator<FileEntry>
        get() = compareByDescending<FileEntry> { it.isDir }
            .thenByDescending {
                when (this) {
                    NAME -> 0L
                    TIME -> it.modified
                    SIZE -> it.size
                }
            }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            .thenBy { it.docId }
}

internal fun filterFiles(entries: List<FileEntry>, query: String): List<FileEntry> {
    val term = query.trim()
    return if (term.isEmpty()) entries else entries.filter { it.name.contains(term, ignoreCase = true) }
}

internal data class BrowserArchive(val name: String, val format: ArchiveFormat, val parts: List<FileEntry>)

internal data class ExtractionPlan(
    val targets: List<BrowserArchive>,
    val skipped: Int,
    val firstIssue: String?
)

/** 只提交选中的组，但分卷从完整目录补齐，队列按用户看到的顺序排列。 */
internal suspend fun planExtraction(
    entries: List<FileEntry>,
    selected: List<FileEntry>,
    probe: suspend (FileEntry) -> ArchiveFormat?
): ExtractionPlan {
    val byName = mutableMapOf<String, FileEntry>()
    val groups = mutableMapOf<String, VolumeResolver.VolumeGroup>()
    val chosen = selected.filter { !it.isDir && VolumeResolver.isArchiveName(it.name) }
        .mapTo(hashSetOf()) { it.name }
    if (chosen.isNotEmpty()) {
        val names = ArrayList<String>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (!entry.isDir && VolumeResolver.isArchiveName(entry.name)) {
                names.add(entry.name) // 保留同名项，由分卷检查报告重号
                byName[entry.name] = entry
            }
        }
        for (group in VolumeResolver.groupNames(names)) {
            for (name in group.names) if (name in chosen) groups[name] = group
        }
    }

    val targets = mutableListOf<BrowserArchive>()
    var skipped = 0
    var firstIssue: String? = null
    val queued = mutableSetOf<String>()
    for (entry in selected) {
        currentCoroutineContext().ensureActive()
        val group = groups[entry.name]
        when {
            entry.isDir -> skipped++
            group?.volumeIssue != null -> {
                skipped++
                if (firstIssue == null) firstIssue = "${group.displayName}：${group.volumeIssue}"
            }
            group != null && (group.format != ArchiveFormat.UNKNOWN || group.names.size > 1) -> {
                if (queued.add(group.names.first())) {
                    targets += BrowserArchive(group.displayName, group.format, group.names.map(byName::getValue))
                }
            }
            group != null || VolumeResolver.isProbeCandidate(entry.name) -> {
                // 伪装包和没有已知格式的单个数字后缀必须探测成功，避免把普通文件加入队列。
                val format = probe(entry)
                if (format != null) targets += BrowserArchive(group?.displayName ?: entry.name, format, listOf(entry))
                else skipped++
            }
            else -> skipped++
        }
    }
    return ExtractionPlan(targets, skipped, firstIssue)
}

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
