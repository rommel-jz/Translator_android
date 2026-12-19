package com.rommel.translator.ui

import com.rommel.translator.storage.SafBrowser
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rommel.translator.ExtractStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@Composable
internal fun ResultShareDialog(tree: Uri, rootId: String, title: String, onClose: (String?) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var path by remember { mutableStateOf("") }
    var cancelled by remember { mutableStateOf(false) }
    val dismiss = { cancelled = true; onClose(null) }
    LaunchedEffect(tree, rootId) {
        try {
            prepareResultShare(context.cacheDir, rootId,
                children = { SafBrowser.listChildren(context, tree, it, requireComplete = true, rejectPartial = true) },
                open = { context.contentResolver.openInputStream(SafBrowser.docUri(tree, it.docId)) },
                progress = { path = it }
            ) { file ->
                if (cancelled) throw CancellationException()
                val status = ExtractStatus.state.value
                check(status.done && status.outputTreeUri == tree && status.outputUri == SafBrowser.docUri(tree, rootId)) {
                    "解压任务已变化，请重新分享"
                }
                check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { "已离开应用，请重新分享" }
                val name = title.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "解压结果" } + ".zip"
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file, name)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "分享解压结果"))
            }
            onClose(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            if (!cancelled) onClose("打包分享失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("正在打包解压结果") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(path.ifBlank { "正在读取文件夹…" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消打包") } }
    )
}
