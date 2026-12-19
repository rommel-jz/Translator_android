package com.rommel.translator.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
internal fun CompressDialog(
    entries: List<FileEntry>, dismiss: () -> Unit, create: (String, ZipSpeed, String) -> Unit
) {
    val single = entries.singleOrNull()
    val suggested = if (single == null) "打包文件" else if (single.isDir) single.name
        else single.name.substringBeforeLast('.').ifBlank { single.name }
    var name by remember { mutableStateOf(suggested) }
    var password by remember { mutableStateOf("") }
    var speed by remember { mutableStateOf(ZipSpeed.NORMAL) }
    val baseName = name.trim().let { if (it.endsWith(".zip", true)) it.dropLast(4) else it }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("压缩为 ZIP") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("已选 ${entries.size} 项，保存到当前文件夹。重名时自动编号，保留原文件。")
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("压缩包名称") }, isError = !validZipName(baseName))
                Text("压缩等级", style = MaterialTheme.typography.labelLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ZipSpeed.entries.forEach {
                        FilterChip(speed == it, { speed = it }, label = { Text(it.label) })
                    }
                }
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("压缩密码（可选）") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Text(if (password.isEmpty()) "留空生成普通 ZIP。" else "文件内容使用 AES-256 加密，文件名仍可见。请自行保存密码。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton({ create("$baseName.zip", speed, password) }, enabled = validZipName(baseName)) {
                Text("开始压缩")
            }
        },
        dismissButton = { TextButton(dismiss) { Text("取消") } }
    )
}

@Composable
internal fun DuplicateDialog(groups: List<DuplicateGroup>, dismiss: () -> Unit, delete: (Set<String>) -> Unit) {
    val context = LocalContext.current
    var selected by remember(groups) { mutableStateOf(emptySet<String>()) }
    var confirm by remember { mutableStateOf(false) }
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val chosen = remember(selected) { groups.flatMap { group -> group.files.filter { it.docId in selected } } }
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("删除所选 ${selected.size} 个副本？") },
            text = {
                Column {
                    Text("预计释放 ${size(chosen.sumOf { it.size })}。删除前将重新核对内容，删除后无法撤销。")
                    LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(chosen) { Text(it.name, Modifier.padding(vertical = 6.dp)) }
                    }
                }
            },
            confirmButton = {
                TextButton({ delete(selected) }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("返回检查") } }
        )
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("发现 ${groups.size} 组重复文件") },
        text = {
            Column {
                Text("仅检查当前文件夹中可核对的非空文件。勾选要删除的副本，每组至少保留一份。",
                    style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    groups.forEachIndexed { index, group ->
                        item {
                            Text("第 ${index + 1} 组 · ${group.files.size} 份 · 每份 ${size(group.files.first().size)}",
                                Modifier.padding(top = 12.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        items(group.files, key = { it.docId }) { item ->
                            val checked = item.docId in selected
                            val enabled = checked || group.files.any { it != item && it.docId !in selected }
                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox) {
                                selected = if (it) selected + item.docId else selected - item.docId
                            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked, onCheckedChange = null, enabled = enabled)
                                Column(Modifier.padding(start = 10.dp)) {
                                    Text(item.name, style = MaterialTheme.typography.bodyMedium)
                                    Text((if (!enabled) "保留 · " else "") + dates.format(Date(item.modified)),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({ confirm = true }, enabled = selected.isNotEmpty()) {
                Text(if (selected.isEmpty()) "选择副本" else "删除所选（${selected.size}）")
            }
        },
        dismissButton = { TextButton(dismiss) { Text("关闭") } }
    )
}
