package com.rommel.translator.ui

import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.rommel.translator.AppEvents
import com.rommel.translator.AppForegroundState
import com.rommel.translator.prefs.PasswordRequests
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.CleanupResult
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.ManualCleanup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RetryInstallCleanupButton() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pending by remember(context) { InstallCleanup.pendingRetries(context) }
        .collectAsState(initial = emptyList())
    val extraction by ExtractStatus.state.collectAsState()
    val installing by ApkSession.busy.collectAsState()
    val manual by ManualCleanup.active.collectAsState()
    var targets by remember { mutableStateOf(emptyList<String>()) }
    var busy by remember { mutableStateOf(false) }
    if (pending.isNotEmpty() || busy) {
        TextButton(enabled = !busy && !extraction.running && !installing && !manual, onClick = { targets = pending }) {
            Text(if (busy) "正在清理…" else "重试安装后清理（${pending.size} 批）")
        }
    }
    if (targets.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { targets = emptyList() },
            title = { Text("重试清理 ${targets.size} 批文件？") },
            text = { Text("请先恢复原文件夹的读写权限。将按原清单重试删除安装后未清理的文件，可能包括原压缩包及分卷。已删除或已修改的文件会跳过。此操作无法撤销。") },
            confirmButton = {
                TextButton(enabled = !extraction.running && !installing && !manual, onClick = {
                    val batches = targets
                    targets = emptyList()
                    busy = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                var deleted = 0
                                var kept = 0
                                var pendingBatches = 0
                                for (id in batches) {
                                    val outcome = runCatching { InstallCleanup.retry(context, id) }.getOrNull()
                                    if (outcome is CleanupResult.Done) {
                                        deleted += outcome.deleted
                                        kept += outcome.kept
                                        if (outcome.retryState != null) pendingBatches++
                                    } else pendingBatches++
                                }
                                "已清理 $deleted 个文件" +
                                    (if (kept > 0) "，保留 $kept 个文件" else "") +
                                    (if (pendingBatches > 0) "，有 $pendingBatches 批未完全清理" else "")
                            }
                            Toast.makeText(context, result, Toast.LENGTH_LONG).show()
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("重试清理") }
            },
            dismissButton = { TextButton(onClick = { targets = emptyList() }) { Text("取消") } }
        )
    }
}

/** 文件页和应用更新共用。只授予安装器读取单个文档的权限，大包也无需在译盒里再复制一份。 */
@Composable
internal fun rememberApkInstaller(onCleaned: () -> Unit): (Uri) -> Unit {
    val context = LocalContext.current
    val pm = context.packageManager
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pendingReason by rememberSaveable { mutableStateOf("") }
    var preparing by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf(0) }
    var fallback by rememberSaveable { mutableStateOf<Uri?>(null) }
    var waitingForSettings by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val resumeTick by AppEvents.resumeTick.collectAsState()
    val extraction by ExtractStatus.state.collectAsState()
    val confirmation by ApkSession.confirmation.collectAsState()
    val feedback by ApkSession.notice.collectAsState()
    LaunchedEffect(resumeTick, extraction.running) {
        if (!extraction.running) withContext(Dispatchers.IO) {
            ApkSession.processConfirmed(context.applicationContext)
        }
    }
    LaunchedEffect(resumeTick, confirmation) {
        val request = confirmation ?: return@LaunchedEffect
        if (!AppForegroundState.isForeground) return@LaunchedEffect
        ApkSession.confirmation.value = null
        try {
            context.startActivity(request)
        } catch (_: Exception) {
            ApkSession.endConfirmation()
            error = "无法打开系统安装确认界面，已保留文件。"
        }
    }
    LaunchedEffect(resumeTick, feedback) {
        val result = feedback ?: return@LaunchedEffect
        if (!AppForegroundState.isForeground) return@LaunchedEffect
        ApkSession.notice.value = null
        if (result.refresh) onCleaned()
        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
    }

    fun systemInstaller(intent: Intent) = pm.queryIntentActivities(
        intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
    ).firstOrNull { it.activityInfo.exported }?.activityInfo

    val directInstaller = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        ApkSession.busy.value = false
    }

    fun install(
        uri: Uri, fromSettings: Boolean = false, direct: Boolean = false,
        keepReason: String = extraction.apks.firstOrNull { it.uri == uri.toString() }?.keepReason.orEmpty()
    ) {
        // 从授权页恢复时进程可能已重建，需恢复此前的占用标记。
        if (fromSettings) ApkSession.busy.value = true
        else if (!ApkSession.busy.compareAndSet(false, true)) return
        if (ManualCleanup.active.value) {
            ApkSession.busy.value = false
            error = "文件正在清理，请稍后再试。"
            return
        }
        try {
            if (!pm.canRequestPackageInstalls()) {
                if (fromSettings) {
                    ApkSession.busy.value = false
                    error = "未允许译盒安装未知应用，已取消本次安装。"
                }
                else {
                    pendingReason = keepReason
                    pending = uri
                }
                return
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("APK", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_RETURN_RESULT, true)
            }
            val registered = if (direct || keepReason.isNotBlank()) null else InstallCleanup.registeredApk(context, uri)
            val id = registered?.let { InstallCleanup.batchId(context, it) }
            if (registered != null && id != null) {
                progress = 0
                preparing = scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            ApkSession.start(context.applicationContext, uri, registered, id) { progress = it }
                        }
                    } catch (e: CancellationException) {
                        ApkSession.busy.value = false
                        throw e
                    } catch (e: Exception) {
                        ApkSession.busy.value = false
                        fallback = uri
                        error = "无法准备安装：${e.message ?: e.javaClass.simpleName}。可以改用系统直接安装，本次会保留文件。"
                    } finally {
                        preparing = null
                    }
                }
                return
            }
            if (!direct && InstallCleanup.enabled(context) && uri.authority != context.packageName + ".fileprovider") {
                val message = keepReason.ifBlank {
                    if (InstallCleanup.batchId(context, uri) != null) "此清单已失效或待重试，本次安装将保留文件"
                    else "此 APK 没有可用的自动清理清单，安装后保留文件"
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
            val installer = systemInstaller(intent)
            if (installer == null) {
                ApkSession.busy.value = false
                error = "找不到系统安装器，请检查它是否已启用。"
                return
            }
            intent.setClassName(installer.packageName, installer.name)
            directInstaller.launch(intent)
        } catch (e: Exception) {
            ApkSession.busy.value = false
            error = "无法打开安装包，请检查文件和读取权限。\n${e.message ?: e.javaClass.simpleName}"
        }
    }

    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val uri = pending
        pending = null
        waitingForSettings = false
        // 设置页没有统一的 resultCode，返回后以实际授权状态为准。
        if (uri != null) install(uri, fromSettings = true, keepReason = pendingReason) else ApkSession.busy.value = false
    }
    if (pending != null && !waitingForSettings) {
        AlertDialog(
            onDismissRequest = { pending = null; ApkSession.busy.value = false },
            title = { Text("允许安装未知应用") },
            text = { Text("请在系统设置中允许来自「译盒」的应用。返回后会打开系统安装器，请仅安装来源可信的 APK。") },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        waitingForSettings = true
                        settings.launch(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        )
                    } catch (_: Exception) {
                        waitingForSettings = false
                        pending = null
                        ApkSession.busy.value = false
                        error = "无法打开授权页。请在系统设置中查找「安装未知应用」，允许译盒后重试。"
                    }
                }) { Text("去设置") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null; ApkSession.busy.value = false }) { Text("取消") }
            }
        )
    }
    preparing?.let { job ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("正在准备安装") },
            text = { Text("已写入系统安装区 $progress%") },
            confirmButton = { TextButton(onClick = { job.cancel() }) { Text("取消") } }
        )
    }
    error?.let { message ->
        val retry = fallback
        AlertDialog(
            onDismissRequest = { error = null; fallback = null },
            title = { Text("未能开始安装") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = {
                    error = null
                    fallback = null
                    if (retry != null) install(retry, direct = true)
                }) { Text(if (retry == null) "知道了" else "直接安装") }
            },
            dismissButton = {
                if (retry != null) TextButton(onClick = { error = null; fallback = null }) { Text("取消") }
            }
        )
    }
    val blocked = pending != null || preparing != null || error != null
    val passwords by remember { PasswordRequests.pending(context) }.collectAsState()
    val busy by ApkSession.busy.collectAsState()
    val prompt = passwords.firstOrNull { !it.deferred }
    if (!blocked && !busy && prompt != null) {
        key(prompt.id) { PasswordRequestDialog(prompt, extraction.running) }
    }
    OfferInstallation(extraction, resumeTick, blocked || prompt != null && !extraction.running) {
        install(Uri.parse(it.uri), keepReason = it.keepReason)
    }
    return { uri -> if (!blocked) install(uri) }
}
