package com.rommel.translator.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.ExtractState
import com.rommel.translator.archive.pastedPassword
import com.rommel.translator.service.ExtractService

@Composable
internal fun ArchivePasswordField(value: String, optional: Boolean = false, onValueChange: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(if (optional) "密码（可选）" else "解压密码") },
        placeholder = { Text("留空可尝试密码本") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(onClick = {
                val password = pastedPassword(clipboard.getText()?.text)
                if (password != null) onValueChange(password)
                else Toast.makeText(context, "请先复制一行密码", Toast.LENGTH_SHORT).show()
            }) { Text("粘贴") }
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    )
}

/** 只提交失败项。口令只在当前界面临时保存，切走或开始新队列后清空。 */
@Composable
internal fun RetryActions(status: ExtractState) {
    val failures = status.failures
    if (status.running || failures.isEmpty()) return
    val context = LocalContext.current
    val single = failures.singleOrNull()
    var edit by remember(failures) { mutableStateOf(false) }
    val passwords = remember(failures) { mutableStateMapOf<Int, String>() }

    fun retry() {
        ExtractService.startBatch(context, failures.mapIndexed { index, item ->
            item.request.copy(password = passwords[index]?.takeIf { it.isNotEmpty() })
        }, retry = true)
        edit = false
    }

    if (single?.needsPassword == true) {
        ArchivePasswordField(passwords[0].orEmpty()) { passwords[0] = it }
    }
    Button(
        onClick = { if (single == null) edit = true else retry() },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp)
    ) {
        Text(if (status.batchTotal > 1) "重试失败项（${failures.size}）" else "重新解压")
    }
    if (!edit) return
    AlertDialog(
        onDismissRequest = { edit = false },
        title = { Text("只重试失败的 ${failures.size} 项") },
        text = {
            LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(failures) { index, item ->
                    Column {
                        Text(item.request.archiveName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (item.needsPassword) {
                            ArchivePasswordField(passwords[index].orEmpty()) { passwords[index] = it }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { retry() }) { Text("开始重试") } },
        dismissButton = { TextButton(onClick = { edit = false }) { Text("取消") } }
    )
}
