package com.rommel.translator.ui

import com.rommel.translator.storage.CopyPhase
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.StorageCheck

/** 只有进度对话框订阅分块进度。每次操作结束时清空，避免旧的子文件名出现在下次操作中。 */
internal class FileProgress {
    var detail by mutableStateOf<CopyProgress?>(null)
        private set
    private var next = 0L

    fun report(value: CopyProgress) {
        val now = SystemClock.elapsedRealtime()
        if (now >= next || value.phase != detail?.phase || value.path != detail?.path) {
            detail = value
            next = now + 120
        }
    }

    fun clear() {
        detail = null
        next = 0L
    }
}

@Composable
internal fun FileOperationDialog(status: String, progress: FileProgress, onStop: () -> Unit) {
    val detail = progress.detail
    val total = detail?.total?.takeIf { it > 0 }
    var stopping by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {},
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (detail == null) status else status.substringBefore('\n'),
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (detail == null || total == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    val fraction = (detail.bytes.toDouble() / total).coerceIn(0.0, 1.0)
                    LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                }
                if (detail != null) {
                    val phase = when (detail.phase) {
                        CopyPhase.PREPARE -> "准备复制"
                        CopyPhase.WRITE -> "正在写入"
                        CopyPhase.VERIFY -> "读回核对"
                        CopyPhase.RECHECK -> "复查源目录"
                        CopyPhase.CLEANUP -> "核对未完成的文件"
                    }
                    val size = when {
                        total != null -> " · ${StorageCheck.size(detail.bytes)} / ${StorageCheck.size(total)}"
                        detail.bytes > 0 -> " · ${StorageCheck.size(detail.bytes)}"
                        else -> ""
                    }
                    Text(phase + size, style = MaterialTheme.typography.bodyMedium)
                    Text(detail.path, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                    if (detail.completed > 0) Text("已核对 ${detail.completed} 个文件",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { stopping = true; onStop() }, enabled = !stopping) {
                Text(if (stopping) "正在停止…" else "停止")
            }
        }
    )
}
