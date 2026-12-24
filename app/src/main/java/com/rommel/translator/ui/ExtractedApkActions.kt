package com.rommel.translator.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.AppForegroundState
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.*
import com.rommel.translator.watch.WatchControl
import com.rommel.translator.watch.WatchInstallOffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private suspend fun ExtractedApk.matches(context: Context) = withContext(Dispatchers.IO) {
    CleanupDocuments.snapshot(context, Uri.parse(uri)) == TrackedFile(uri, name, size, modified)
}

/** 监听队首不依赖解压进度。后续包的每次进度刷新都不应打断文件核对。 */
@Composable
internal fun OfferInstallation(status: ExtractState, resumeTick: Int, blocked: Boolean, onInstall: (ExtractedApk) -> Unit) {
    val context = LocalContext.current
    val queue by remember(context) { WatchInstallOffer.pending(context) }.collectAsState()
    val offer = queue.head
    val manual = status.takeIf { it.autoInstallPending }
    if (offer == null && manual == null) return
    val busy by ApkSession.busy.collectAsState()
    val cleaning by ManualCleanup.active.collectAsState()
    LaunchedEffect(offer, manual, resumeTick, blocked, busy, cleaning) {
        if (!AppForegroundState.isForeground || blocked || busy || cleaning) return@LaunchedEffect
        val apk = offer?.apk ?: manual?.apks?.singleOrNull()
        val ready = apk != null && apk.modified > 0 && apk.matches(context)
        if (!AppForegroundState.isForeground ||
            ApkSession.busy.value || ManualCleanup.active.value) return@LaunchedEffect
        if (offer != null) {
            if (!WatchInstallOffer.consume(context, offer)) return@LaunchedEffect
        } else {
            if (ExtractStatus.state.value !== manual) return@LaunchedEffect
            ExtractStatus.update { it.copy(autoInstallPending = false) }
            if (!WatchControl.allowInstall(context, manual?.watchToken)) return@LaunchedEffect
        }
        if (ready) onInstall(apk)
        else Toast.makeText(context, "安装包已变化或无法读取，已跳过", Toast.LENGTH_LONG).show()
    }
}

@Composable
internal fun ExtractedApkActions(
    status: ExtractState,
    onInstall: (Uri) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    if (status.running || status.apks.isEmpty()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val busy by ApkSession.busy.collectAsState()
    val cleaning by ManualCleanup.active.collectAsState()
    var picking by remember(status) { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    fun install(apk: ExtractedApk) {
        picking = false
        checking = true
        scope.launch {
            val valid = apk.matches(context)
            checking = false
            if (!valid) {
                Toast.makeText(context, "安装包已变化或无法读取，请重新打开文件夹", Toast.LENGTH_LONG).show()
            } else if (AppForegroundState.isForeground && !ApkSession.busy.value && !ManualCleanup.active.value) {
                onInstall(Uri.parse(apk.uri))
            }
        }
    }
    val single = status.apks.singleOrNull()?.takeIf { status.apkCount == 1 }
    Button(
        onClick = { if (single == null) picking = true else install(single) },
        enabled = !busy && !cleaning && !checking,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) {
        val label = when {
            checking -> "正在核对…"
            compact -> if (single == null) "选择安装包" else "安装应用"
            single != null -> "安装 ${single.name}"
            else -> "选择安装包（${status.apkCount} 个）"
        }
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (picking) AlertDialog(
        onDismissRequest = { picking = false },
        title = { Text("选择安装包") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                if (status.apkCount > status.apks.size) item {
                    Text("列出 ${status.apks.size} 个已核对的安装包，其余请在解压目录查看。")
                }
                items(status.apks) { apk ->
                    TextButton(onClick = { install(apk) }, enabled = !busy && !cleaning && !checking) {
                        ApkSummary(apk, compact = true)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picking = false }) { Text("取消") } }
    )
}
