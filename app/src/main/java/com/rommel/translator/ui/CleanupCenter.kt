package com.rommel.translator.ui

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.AppEvents
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.ManualPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CleanupCenter() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ExtractStatus.state.collectAsState()
    val installing by ApkSession.busy.collectAsState()
    val working by ManualCleanup.active.collectAsState()
    val resume by AppEvents.resumeTick.collectAsState()
    var inventory by remember { mutableStateOf<ManualCleanup.Inventory?>(null) }
    var selected by remember { mutableStateOf(ManualCleanup.Selection()) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val blocked = state.running || installing || working
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    LaunchedEffect(refresh, blocked, resume) {
        inventory = null
        selected = ManualCleanup.Selection()
        confirm = false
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

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("清理中心", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { refresh++ }, enabled = !blocked && inventory != null) { Text("刷新") }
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
                    "仅列出最近 20 批可核对的记录，包括取消或写入失败后留下的文件。未完成任务只清理解压结果，安装后自动清理的批次不在此显示。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (cache.isEmpty() && plans.isEmpty()) {
                    Text("当前没有可清理的文件", style = MaterialTheme.typography.bodyMedium)
                } else {
                    if (cache.isNotEmpty()) {
                        CleanupChoice("闲置缓存", "超过 24 小时 · ${cache.size} 个文件", size(cache.sumOf { it.size }),
                            selected.cache.isNotEmpty()) { selected = selected.copy(cache = if (it) cache else emptyList()) }
                    }
                    for (plan in plans) {
                        HorizontalDivider()
                        Text(plan.path(), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (plan.source.count > 0) {
                            CleanupChoice("原包及分卷", plan.source.preview(), size(plan.source.size), plan in selected.sources) {
                                selected = selected.copy(sources = if (it) selected.sources + plan else selected.sources - plan)
                            }
                        }
                        if (plan.hasOutput) {
                            CleanupChoice(plan.outputLabel(), plan.outputPreview(), size(plan.output.size), plan in selected.outputs) {
                                selected = selected.copy(outputs = if (it) selected.outputs + plan else selected.outputs - plan)
                            }
                        }
                    }
                    Button(onClick = { confirm = true }, enabled = selected.items > 0, modifier = Modifier.fillMaxWidth()) {
                        Text(if (selected.items == 0) "请选择要清理的内容" else "清理所选 · ${size(selected.size)}")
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
                    Text("预计释放 ${size(choice.size)}。删除无法撤销，已修改的文件会跳过。只移除本次创建且仍为空的文件夹。")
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
                            message = "已清理 ${result.deleted} 项，释放 ${size(result.bytes)}" +
                                if (result.skipped > 0) "，跳过 ${result.skipped} 项" else ""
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

private fun ManualPlan.Summary.preview() = names.joinToString("、") + if (count > names.size) " 等 $count 个文件" else ""

private fun ManualPlan.outputLabel() = if (incomplete) "未完成的解压任务" else "解压结果"

private fun ManualPlan.outputPreview() =
    if (folderCount > 0) "$folderCount 个文件夹，仅清理空文件夹" else output.preview()

private fun ManualPlan.path() = runCatching {
    DocumentsContract.getDocumentId(Uri.parse(rootUri)).substringAfter(':').takeIf { it.endsWith(title) }
}.getOrNull() ?: title

@Composable
private fun CleanupChoice(title: String, description: String, size: String, selected: Boolean, select: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox, onValueChange = select).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = selected, onCheckedChange = null)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(size, style = MaterialTheme.typography.bodyMedium)
    }
}
