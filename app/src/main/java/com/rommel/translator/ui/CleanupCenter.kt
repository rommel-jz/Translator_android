package com.rommel.translator.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.AppEvents
import com.rommel.translator.AppForegroundState
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.ManualPlan
import com.rommel.translator.storage.SafBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CleanupCenter(onOpenOutput: (Uri, String, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ExtractStatus.state.collectAsState()
    val installing by ApkSession.busy.collectAsState()
    val working by ManualCleanup.active.collectAsState()
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("手动清理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("按需清理历史记录中的文件和闲置缓存，不影响自动清理。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { expanded = !expanded }, enabled = !working) {
            Text(if (expanded) "收起清单" else "查看清单")
        }
    }
    if (!expanded) return
    val resume by AppEvents.resumeTick.collectAsState()
    var inventory by remember { mutableStateOf<ManualCleanup.Inventory?>(null) }
    var selected by remember { mutableStateOf(ManualCleanup.Selection()) }
    var confirm by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf<ManualPlan?>(null) }
    var failedOpen by remember { mutableStateOf<ManualPlan?>(null) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val blocked = state.running || installing || working
    val canChoose = !blocked && opening == null && !confirm
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    LaunchedEffect(refresh, blocked, resume) {
        inventory = null
        selected = ManualCleanup.Selection()
        confirm = false
        opening = null
        failedOpen = null
        if (blocked) return@LaunchedEffect
        try {
            inventory = withContext(Dispatchers.IO) { ManualCleanup.scan(context.applicationContext) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "未能读取清单，请检查文件夹权限后刷新"
            inventory = ManualCleanup.Inventory(emptyList(), emptyList())
        }
    }

    LaunchedEffect(opening) {
        val plan = opening ?: return@LaunchedEffect
        val before = inventory
        val tick = resume
        val scan = refresh
        try {
            if (before == null || plan !in before.plans || blocked || confirm) return@LaunchedEffect
            val folder = try {
                withContext(Dispatchers.IO) { plan.outputDirectory(context.applicationContext) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // 查询期间可能切到后台、刷新清单或启动另一项操作。
            if (opening !== plan || before !== inventory || scan != refresh || confirm ||
                !AppForegroundState.isForeground || AppEvents.resumeTick.value != tick ||
                ExtractStatus.state.value.running || ApkSession.busy.value || ManualCleanup.active.value) {
                return@LaunchedEffect
            }
            if (folder == null) failedOpen = plan
            else onOpenOutput(folder.first, folder.second.docId, folder.second.name)
        } finally {
            if (opening === plan) opening = null
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("清理中心", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { refresh++ }, enabled = canChoose && inventory != null) { Text("刷新") }
        }
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        val list = inventory
        when {
            blocked -> Text(if (working) "正在清理所选文件…" else "解压或安装结束后可清理文件")
            list == null -> {
                Text("正在核对清单…", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            else -> {
                val cache = list.cache
                val plans = list.plans
                Text(
                    "列出最近 20 批记录，包括取消或写入失败后留下的内容。未完成任务只清理已核对的解压结果。安装后自动清理的批次不在此显示。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (cache.isEmpty() && plans.isEmpty()) {
                    Text("当前没有可清理的文件", style = MaterialTheme.typography.bodyMedium)
                } else {
                    if (cache.isNotEmpty()) {
                        CleanupChoice("闲置缓存", "超过 24 小时 · ${cache.size} 个文件", size(cache.sumOf { it.size }),
                            selected.cache.isNotEmpty(), canChoose) { selected = selected.copy(cache = if (it) cache else emptyList()) }
                    }
                    for (plan in plans) {
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(plan.path(), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (plan.hasOutput || plan.reviewRequired) {
                                TextButton(
                                    enabled = canChoose,
                                    onClick = {
                                        failedOpen = null
                                        opening = plan
                                    }
                                ) { Text(if (opening === plan) "正在核对…" else "查看目录") }
                            }
                        }
                        if (failedOpen === plan) {
                            Text("暂时无法打开目录。请检查目录是否已移动、删除或失去授权，然后刷新。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        if (plan.reviewRequired) {
                            Text("部分内容无法核对，已排除在清理范围外。请打开目录查看。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (plan.source.count > 0) {
                            CleanupChoice("原包及分卷", plan.source.preview(), size(plan.source.size), plan in selected.sources, canChoose) {
                                selected = selected.copy(sources = if (it) selected.sources + plan else selected.sources - plan)
                            }
                        }
                        if (plan.hasOutput) {
                            val bytes = if (plan.output.count > 0) size(plan.output.size) else null
                            CleanupChoice(plan.outputLabel(), plan.outputPreview(), bytes, plan in selected.outputs, canChoose) {
                                selected = selected.copy(outputs = if (it) selected.outputs + plan else selected.outputs - plan)
                            }
                        }
                    }
                    if (cache.isNotEmpty() || plans.any { it.hasOutput || it.source.count > 0 }) {
                        Button(onClick = { confirm = true }, enabled = canChoose && selected.items > 0,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(when {
                                selected.items == 0 -> "未选择文件或文件夹"
                                selected.files == 0 -> "清理所选 · ${selected.folders} 个文件夹"
                                else -> "清理所选 · ${size(selected.size)}"
                            })
                        }
                    }
                }
            }
        }
    }
    if (confirm && !blocked) {
        val choice = selected
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("删除所选 ${choice.items} 项？") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val estimate = if (choice.files > 0) "预计释放 ${size(choice.size)}。" else ""
                    Text("${estimate}删除无法撤销，已修改的文件会跳过。只移除本次创建且仍为空的文件夹。")
                    if (choice.cache.isNotEmpty()) Text("闲置缓存 · ${choice.cache.size} 个文件")
                    for (plan in choice.sources + choice.outputs) {
                        Text(plan.path(), fontWeight = FontWeight.SemiBold)
                        if (plan in choice.sources) Text("原包及分卷 · ${plan.source.preview()}")
                        if (plan in choice.outputs) Text("${plan.outputLabel()} · ${plan.outputPreview()}")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    message = ""
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                ManualCleanup.remove(context.applicationContext, choice) { ApkSession.busy.value }
                            }
                            message = buildString {
                                append("已清理 ${result.deleted} 项")
                                if (result.bytes > 0) append("，释放 ${size(result.bytes)}")
                                if (result.skipped > 0) append("，跳过 ${result.skipped} 项")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            message = "清理中断，请刷新后查看剩余文件"
                        } finally {
                            refresh++
                        }
                    }
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
        )
    }
}

/** 使用清单里原先获批的树 URI，目录 ID 可能是提供方分配的任意字符串。 */
private fun ManualPlan.outputDirectory(context: Context): Pair<Uri, FileEntry>? {
    if (!hasOutput && !reviewRequired) return null
    val root = Uri.parse(rootUri)
    val authority = root.authority?.takeIf { it.isNotBlank() } ?: return null
    if (root.scheme != "content" || !DocumentsContract.isTreeUri(root)) return null
    val treeId = DocumentsContract.getTreeDocumentId(root)
    val id = DocumentsContract.getDocumentId(root)
    if (treeId.isBlank() || id.isBlank() || id == treeId) return null
    val tree = DocumentsContract.buildTreeDocumentUri(authority, treeId)
    if (SafBrowser.docUri(tree, id) != root) return null
    val entry = SafBrowser.currentEntry(context, tree, id, rejectPartial = true) ?: return null
    return if (entry.isDir && entry.name.isNotBlank()) tree to entry else null
}

private fun ManualPlan.Summary.preview() = names.joinToString("、") + if (count > names.size) " 等 $count 个文件" else ""

private fun ManualPlan.outputLabel() = when {
    reviewRequired && folderCount > 0 -> "可清理的空文件夹"
    incomplete -> "未完成的解压任务"
    else -> "解压结果"
}

private fun ManualPlan.outputPreview() =
    if (folderCount > 0) "$folderCount 个文件夹，仅清理空文件夹" else output.preview()

private fun ManualPlan.path() = runCatching {
    DocumentsContract.getDocumentId(Uri.parse(rootUri)).substringAfter(':').takeIf { it.endsWith(title) }
}.getOrNull() ?: title

@Composable
private fun CleanupChoice(
    title: String, description: String, size: String?, selected: Boolean, enabled: Boolean, select: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = select)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (size != null) Text(size, style = MaterialTheme.typography.bodyMedium)
    }
}
