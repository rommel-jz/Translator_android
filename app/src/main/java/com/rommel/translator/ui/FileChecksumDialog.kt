package com.rommel.translator.ui

import com.rommel.translator.storage.SafBrowser
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rommel.translator.archive.StorageCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FileChecksumDialog(tree: Uri, item: FileEntry, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val clipboard = LocalClipboardManager.current
    var bytes by remember(item) { mutableLongStateOf(0L) }
    var digest by remember(item) { mutableStateOf<String?>(null) }
    var failure by remember(item) { mutableStateOf<String?>(null) }
    var expected by remember(item) { mutableStateOf("") }
    var copied by remember(item) { mutableStateOf(false) }
    LaunchedEffect(tree, item) {
        try {
            digest = withContext(Dispatchers.IO) {
                var next = 0L
                fileSha256(item,
                    current = { SafBrowser.currentEntry(context, tree, item.docId, rejectPartial = true) },
                    open = { context.contentResolver.openInputStream(SafBrowser.docUri(tree, item.docId)) }
                ) { count ->
                    val now = SystemClock.elapsedRealtime()
                    if (now >= next) {
                        bytes = count
                        next = now + 120L
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message?.take(180) ?: "无法读取文件，请检查文件夹权限"
        }
    }
    val result = digest
    val error = failure
    val reading = result == null && error == null
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (reading) "正在计算 SHA-256" else "文件 SHA-256") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                when {
                    error != null -> Text(error, color = MaterialTheme.colorScheme.error)
                    result != null -> {
                        SelectionContainer {
                            Text(result, fontFamily = FontFamily.Monospace, letterSpacing = 0.sp,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        val comparison = parseSha256(expected)
                        val invalid = expected.isNotBlank() && comparison == null
                        val mismatch = comparison != null && comparison != result
                        OutlinedTextField(
                            value = expected,
                            onValueChange = { expected = it },
                            singleLine = true,
                            label = { Text("粘贴 SHA-256 比对") },
                            isError = invalid || mismatch,
                            modifier = Modifier.fillMaxWidth()
                        )
                        val message = when {
                            invalid -> "请输入 64 位十六进制校验值，也可带 sha256: 前缀"
                            comparison == null -> "可粘贴发布方提供的校验值，文件内容只在本机读取。"
                            comparison == result -> "校验值一致"
                            else -> "校验值不一致"
                        }
                        Text(message, style = MaterialTheme.typography.bodyMedium, color = when {
                            invalid || mismatch -> MaterialTheme.colorScheme.error
                            comparison != null -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        })
                    }
                    item.size > 0 -> {
                        val fraction = (bytes.toDouble() / item.size).coerceIn(0.0, 1.0)
                        LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                        Text("${(fraction * 100).toInt()}% · ${StorageCheck.size(bytes)} / ${StorageCheck.size(item.size)}")
                    }
                    else -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("已读取 ${StorageCheck.size(bytes)}")
                    }
                }
            }
        },
        dismissButton = {
            if (result != null) TextButton(onClick = {
                clipboard.setText(AnnotatedString(result))
                copied = true
            }) { Text(if (copied) "已复制" else "复制校验值") }
        },
        confirmButton = { TextButton(onClick = close) { Text(if (reading) "取消计算" else "关闭") } }
    )
}
