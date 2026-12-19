package com.rommel.translator.ui

import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** 文件页和应用更新共用。只授予安装器读取单个文档的权限，大包也无需在译盒里再复制一份。 */
@Composable
internal fun rememberApkInstaller(): (Uri) -> Unit {
    val context = LocalContext.current
    val pm = context.packageManager
    var pending by rememberSaveable { mutableStateOf<Uri?>(null) }
    var waitingForSettings by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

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
            // 译盒自身也接收 */*，普通的隐式 VIEW 会弹出含译盒的打开方式列表。
            val installer = pm.queryIntentActivities(
                intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
            ).firstOrNull { it.activityInfo.exported }?.activityInfo
            if (installer == null) {
                error = "找不到系统安装器，请检查它是否已启用。"
                return
            }
            intent.setClassName(installer.packageName, installer.name)
            context.startActivity(intent)
        } catch (e: Exception) {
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
    return { uri -> if (pending == null) install(uri) }
}
