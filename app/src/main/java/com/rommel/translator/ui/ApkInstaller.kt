package com.rommel.translator.ui

import android.app.Activity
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.rommel.translator.archive.CleanupResult
import com.rommel.translator.archive.InstallCleanup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 文件页和应用更新共用。只授予安装器读取单个文档的权限，大包也无需在译盒里再复制一份。 */
@Composable
@Suppress("DEPRECATION") // 通过系统安装器的 EXTRA_RETURN_RESULT 获取结果，继续直接传递 SAF 文档。
internal fun rememberApkInstaller(onCleaned: () -> Unit): (Uri) -> Unit {
    val context = LocalContext.current
    val pm = context.packageManager
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<Uri?>(null) }
    var installing by rememberSaveable { mutableStateOf<Uri?>(null) }
    var batchId by rememberSaveable { mutableStateOf<String?>(null) }
    var waitingForSettings by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val installerResult = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val apk = installing
        val id = batchId
        installing = null
        batchId = null
        if (apk != null && id != null) {
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        InstallCleanup.finish(context, apk, id, result.resultCode == Activity.RESULT_OK)
                    }.getOrNull()
                }
                val text = when (outcome) {
                    null -> "自动清理中断，请检查剩余文件"
                    CleanupResult.Keep -> "未确认安装成功或文件有变化，已保留文件"
                    is CleanupResult.Wait -> "还有 ${outcome.remaining} 个 APK 待安装，暂不清理"
                    is CleanupResult.Done -> {
                        onCleaned()
                        if (outcome.kept == 0) "安装成功，已清理 ${outcome.deleted} 个文件"
                        else "已清理 ${outcome.deleted} 个文件，另有 ${outcome.kept} 个文件保留或无法删除"
                    }
                }
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun systemInstaller(intent: Intent) = pm.queryIntentActivities(
        intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
    ).firstOrNull { it.activityInfo.exported }?.activityInfo

    fun install(uri: Uri, fromSettings: Boolean = false) {
        try {
            if (!pm.canRequestPackageInstalls()) {
                if (fromSettings) error = "未允许译盒安装未知应用，已取消本次安装。"
                else pending = uri
                return
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("APK", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val id = InstallCleanup.batchId(context, uri)
            if (id != null) {
                val request = Intent(intent).setAction(Intent.ACTION_INSTALL_PACKAGE)
                    .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                val target = systemInstaller(request)
                if (target != null) {
                    installing = uri
                    batchId = id
                    installerResult.launch(request.setClassName(target.packageName, target.name))
                    return
                }
                Toast.makeText(context, "系统安装器不支持返回结果，本次保留文件", Toast.LENGTH_LONG).show()
            }
            // 更新包、普通 APK 及不支持结果回传的机型沿用原有安装方式。
            val installer = systemInstaller(intent)
            if (installer == null) {
                error = "找不到系统安装器，请检查它是否已启用。"
                return
            }
            intent.setClassName(installer.packageName, installer.name)
            context.startActivity(intent)
        } catch (e: Exception) {
            installing = null
            batchId = null
            error = "无法打开安装包，请检查文件和读取权限。\n${e.message ?: e.javaClass.simpleName}"
        }
    }

    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val uri = pending
        pending = null
        waitingForSettings = false
        // 设置页没有统一的 resultCode，返回后以实际授权状态为准。
        if (uri != null) install(uri, fromSettings = true)
    }
    if (pending != null && !waitingForSettings) {
        AlertDialog(
            onDismissRequest = { pending = null },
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
                        error = "无法打开授权页。请在系统设置中查找「安装未知应用」，允许译盒后重试。"
                    }
                }) { Text("去设置") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            }
        )
    }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("未能开始安装") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } }
        )
    }
    return { uri -> if (pending == null && installing == null) install(uri) }
}
