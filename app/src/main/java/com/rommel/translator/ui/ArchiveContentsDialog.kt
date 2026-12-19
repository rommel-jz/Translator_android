package com.rommel.translator.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.ArchivePreview
import com.rommel.translator.archive.ArchivePreviewLoader
import com.rommel.translator.archive.EntrySelection
import com.rommel.translator.archive.PreviewEntry
import com.rommel.translator.archive.StorageCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 200

internal fun archiveSelectionProblem(entries: Collection<PreviewEntry>): String? = when {
    entries.isEmpty() -> "请先勾选要提取的文件"
    entries.size > PreviewEntry.MAX_SELECTED -> "一次最多提取 ${PreviewEntry.MAX_SELECTED} 个文件"
    entries.sumOf { it.name.length.toLong() } > PreviewEntry.MAX_PATH_CHARS ->
        "所选文件的路径总长度超过 ${PreviewEntry.MAX_PATH_CHARS} 个字符，请分批提取"
    else -> try {
        EntrySelection(entries.toList())
        null
    } catch (_: IllegalArgumentException) {
        "无法核对选中的文件，请重新预览"
    } catch (_: ArithmeticException) {
        "所选文件大小超出限制"
    }
}

internal fun ArchivePreview.singleApkForExtraction(): PreviewEntry? =
    entries.singleOrNull()?.takeIf { selectable && matchCount == 1 && it.name.endsWith(".apk", true) }

@Composable
internal fun ArchiveContentsDialog(
    archive: ArchiveFile,
    password: String?,
    initial: ArchivePreview,
    canExtract: Boolean,
    onExtract: (List<PreviewEntry>) -> Unit,
    onClose: () -> Unit
) = key(archive, initial) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changesAllowed by rememberUpdatedState(canExtract)
    val extract by rememberUpdatedState(onExtract)
    val list = rememberLazyListState()
    var info by remember { mutableStateOf(initial) }
    var page by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var apkOnly by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf<Long?>(null) }
    // 同名条目可以共存，搜索和翻页都沿用全包文件序号。
    var selected by remember { mutableStateOf(emptyMap<Int, PreviewEntry>()) }
    LaunchedEffect(Unit) {
        available = withContext(Dispatchers.IO) { context.cacheDir.usableSpace }
    }

    fun notifyUser(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun submit(entries: Collection<PreviewEntry>) {
        if (!changesAllowed || !info.selectable) return
        val problem = archiveSelectionProblem(entries)
        if (problem != null) notifyUser(problem) else extract(entries.sortedBy { it.index })
    }

    // 仅在提交搜索时重新读目录，避免每次输入都重新缓存大包。
    fun load(filter: String, target: Int, apks: Boolean, shortcut: Boolean = false) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ArchivePreviewLoader.load(
                        context, archive, password,
                        limit = if (shortcut) PreviewEntry.MAX_SELECTED else PAGE_SIZE,
                        query = filter, offset = target * PAGE_SIZE, apkOnly = apks
                    )
                }
                if (shortcut && result.matchCount == 0) {
                    notifyUser("包内未找到 APK 文件")
                    return@launch
                }
                if (!result.selectable || result.entries.any { it.index in selected && selected[it.index] != it }) {
                    if (selected.isNotEmpty()) notifyUser("目录已变化，请重新勾选")
                    selected = emptyMap()
                }
                info = result
                input = filter
                query = filter
                page = target
                apkOnly = apks
                val single = if (shortcut) result.singleApkForExtraction() else null
                if (single != null && changesAllowed) submit(listOf(single))
                else list.scrollToItem(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notifyUser("读取失败，${e.message ?: e.javaClass.simpleName}")
            } finally {
                loading = false
            }
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val focus = LocalFocusManager.current
        fun search() {
            focus.clearFocus()
            load(input.trim(), 0, apkOnly)
        }
        val selectable = info.selectable && canExtract
        Surface(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(archive.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = onClose) { Text("关闭") }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                    item {
                        PreviewSpace(info, available)
                        OutlinedTextField(
                            value = input, onValueChange = { input = it }, enabled = !loading,
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(if (apkOnly) "搜索 APK 路径" else "搜索包内文件名或路径") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { search() }),
                            trailingIcon = {
                                IconButton(onClick = { search() }, enabled = !loading) {
                                    Icon(Icons.Outlined.Search, "搜索")
                                }
                            }
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (apkOnly) "${info.matchCount} 个 APK" else "匹配 ${info.matchCount} 项",
                                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                            if (apkOnly || query.isNotEmpty() || input.isNotEmpty()) {
                                TextButton(onClick = {
                                    focus.clearFocus()
                                    load("", 0, false)
                                }, enabled = !loading) { Text("全部文件") }
                            }
                            if (!apkOnly && selectable && selected.isEmpty()) {
                                TextButton(onClick = {
                                    focus.clearFocus()
                                    load("", 0, true, shortcut = true)
                                }, enabled = !loading) { Text("提取 APK") }
                            }
                        }
                        Text(when {
                            !info.selectable -> "此格式仅支持预览和整包解压"
                            !canExtract -> "暂时无法提取，可继续浏览"
                            apkOnly -> "请选择要提取的 APK，提取后保留原包"
                            selected.isNotEmpty() -> "可跨页勾选，提取后保留原包"
                            else -> "勾选提取会保留原包。点「提取 APK」时，若全包只有一个 APK 会直接提取。"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp))
                        HorizontalDivider()
                    }
                    // 快捷查询会多取一些结果，翻页仍按普通搜索的页长。
                    items(info.entries.take(PAGE_SIZE)) { entry ->
                        val checked = entry.index in selected
                        val allow = selectable && entry.index >= 0 && !entry.isDirectory
                        val action = if (!allow) Modifier else Modifier.toggleable(
                            value = checked, enabled = !loading, role = Role.Checkbox
                        ) {
                            if (checked) selected = selected - entry.index
                            else {
                                val next = selected + (entry.index to entry)
                                val problem = archiveSelectionProblem(next.values)
                                if (problem == null) selected = next else notifyUser(problem)
                            }
                        }
                        Row(Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (allow) Checkbox(checked, onCheckedChange = null, enabled = !loading,
                                modifier = Modifier.padding(end = 10.dp))
                            Text(entry.name, Modifier.weight(1f).padding(vertical = 8.dp),
                                style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            Text(if (entry.size < 0) "未知" else StorageCheck.size(entry.size),
                                Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider()
                    }
                    if (info.entries.isEmpty()) item {
                        Text("没有匹配的文件", modifier = Modifier.padding(vertical = 16.dp))
                    }
                }
                if (info.matchCount > PAGE_SIZE || page > 0) {
                    val last = (info.matchCount - 1).coerceAtLeast(0) / PAGE_SIZE
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { load(query, page - 1, apkOnly) }, enabled = !loading && page > 0) {
                            Text("上一页")
                        }
                        Text("${page + 1} / ${last + 1}", style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = { load(query, page + 1, apkOnly) }, enabled = !loading && page < last) {
                            Text("下一页")
                        }
                    }
                }
                if (selected.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { selected = emptyMap() }, enabled = !loading) { Text("清空选择") }
                        Button(onClick = { submit(selected.values) }, enabled = !loading && selectable,
                            modifier = Modifier.weight(1f)) {
                            Text("提取所选（${selected.size}）")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewSpace(info: ArchivePreview, available: Long?) {
    val warning = available?.let { StorageCheck.problem(info.totalSize, it, "整包解压时手机存储") }
    Column(Modifier.padding(vertical = 8.dp)) {
        Text("全包 ${info.totalCount} 个文件 · 约 ${StorageCheck.size(info.totalSize)}" +
            if (info.hasUnknownSize) "（部分大小未知）" else "",
            style = MaterialTheme.typography.bodyMedium)
        if (available != null) {
            Text(warning ?: "手机可用 ${StorageCheck.size(available)}，提取前会复查空间",
                style = MaterialTheme.typography.bodySmall,
                color = if (warning == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        }
    }
}
