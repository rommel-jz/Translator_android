package com.rommel.translator.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.SavedPassword
import com.rommel.translator.service.ExtractService
import com.rommel.translator.watch.WatchControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Composable
internal fun CleanupSettings(onOpenOutput: (Uri, String, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cleanupEnabled by remember { mutableStateOf(InstallCleanup.enabled(context)) }
    var confirmCleanup by rememberSaveable { mutableStateOf(false) }
    var deleteSources by remember { mutableStateOf(SourceCleanup.enabled(context)) }
    var confirmDeleteSources by rememberSaveable { mutableStateOf(false) }
    val watch by WatchControl.config(context).collectAsState()

    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text("自动清理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp))
            Text("开启后，符合条件的新任务会自动清理，无需逐个勾选。已有文件不会补删。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OptionSwitch(
                "解压成功后删除原压缩包",
                "写入并核对成功后立即删除原包和同组分卷，保留解出的文件。",
                deleteSources
            ) { enabled ->
                if (enabled) confirmDeleteSources = true
                else {
                    SourceCleanup.setEnabled(context, false)
                    deleteSources = false
                }
            }
            HorizontalDivider()
            OptionSwitch(
                "安装成功后自动清理",
                if (deleteSources) "通过译盒装完本次解出的全部 APK 后，再清理解出的文件。"
                else "通过译盒装完本次解出的全部 APK 后，删除解出的文件、原包和同组分卷。",
                cleanupEnabled
            ) { enabled ->
                if (enabled) confirmCleanup = true
                else {
                    InstallCleanup.setEnabled(context, false)
                    cleanupEnabled = false
                    scope.launch(Dispatchers.IO) { InstallCleanup.discardUnusedRecords(context) }
                }
            }
            if (cleanupEnabled) RetryInstallCleanupButton()
            if (watch.enabled && (cleanupEnabled || deleteSources)) {
                val kept = watch.folders.filter { !it.rules.notifyOnly && !it.rules.allowCleanup }
                HorizontalDivider()
                val hint = if (kept.isEmpty()) "监听目录的新下载也按以上设置自动清理，无需单独开启。"
                    else "以下目录单独设为保留文件，可在「下载后自动解压」的目录规则中修改。\n" +
                        kept.joinToString("、") { it.name }
                Text(hint, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 10.dp))
            }
        }
    }
    if (confirmDeleteSources) {
        AlertDialog(
            onDismissRequest = { confirmDeleteSources = false },
            title = { Text("解压后立即删除原包？") },
            text = { Text("完整解压成功后立即删除原包和分卷，包括作为压缩包使用的图片、视频或文档。外部分享和监听目录的新下载也适用，单独设为保留的目录除外。勾选提取会保留原包。删除无法撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    SourceCleanup.setEnabled(context, true)
                    deleteSources = true
                    confirmDeleteSources = false
                }) { Text("确认开启") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteSources = false }) { Text("取消") } }
        )
    }
    if (confirmCleanup) {
        AlertDialog(
            onDismissRequest = { confirmCleanup = false },
            title = { Text("开启安装后自动清理？") },
            text = { Text(if (deleteSources) "安装成功后还会删除本次解出的 APK、说明等文件。只对完整解压生效，含监听目录的新下载，单独设为保留的目录除外。删除无法撤销。"
                else "安装成功后删除本次完整解出的文件、原包和全部分卷，包括用作压缩包的图片、视频或文档。勾选提取不自动清理。含监听目录的新下载，单独设为保留的目录除外。删除无法撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    InstallCleanup.setEnabled(context, true)
                    cleanupEnabled = true
                    confirmCleanup = false
                }) { Text("确认开启") }
            },
            dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text("取消") } }
        )
    }
    CleanupCenter(onOpenOutput)
}

@Composable
internal fun PasswordSettings(vaultEntries: List<SavedPassword>, onChange: (List<SavedPassword>) -> Unit) {
    val context = LocalContext.current
    // 密码本
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "密码本",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (vaultEntries.isNotEmpty()) {
                    TextButton(onClick = {
                        PasswordVault.clear(context)
                        onChange(emptyList())
                        Toast.makeText(context, "已清空密码本", Toast.LENGTH_SHORT).show()
                    }) { Text("清空") }
                }
            }
            if (vaultEntries.isEmpty()) {
                Text(
                    "成功解压后会记住密码。下次需要时，可以手动从密码本选择。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                vaultEntries.forEach { entry ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.archiveKey,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                entry.password,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(onClick = {
                            PasswordVault.remove(context, entry.archiveKey)
                            onChange(PasswordVault.entries(context))
                        }) { Text("删除") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OpeningSettings(autoExtractIncoming: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    OptionSwitch("从其他应用打开时自动解压", "将单个压缩包或同组分卷分享给译盒，或选择用译盒打开，就会解压到默认文件夹。", autoExtractIncoming) {
        onChange(it)
        ExtractionOptions.set(context, ExtractionOptions.INCOMING, it)
    }
    // 打开方式与默认解压应用
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "打开方式与默认应用",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "长按压缩包选「用其他方式打开」即可看到译盒。想设为默认，点下面按钮到系统里允许，或测试后选「始终」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { openDefaultAppSettings(context) },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text("设为默认解压应用")
            }
            OutlinedButton(
                onClick = {
                    if (!launchDefaultAppTest(context)) {
                        Toast.makeText(context, "无法调起系统选择器", Toast.LENGTH_SHORT).show()
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text("用压缩包测试一次")
            }
        }
    }
}

@Composable
internal fun BackgroundSettings(overlayEnabled: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    // 后台保活提示
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "后台解压说明",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                if (vivoPowerSettings) vivoPowerHint
                else "如果常驻通知的检查时间长时间不更新，请在系统电池设置中允许译盒在后台运行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { openBatterySettings(context) },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text(if (vivoPowerSettings) "打开后台耗电管理" else "关闭电池优化")
            }
            OutlinedButton(
                onClick = {
                    val next = !overlayEnabled
                    onChange(next)
                    if (next) {
                        ExtractService.enableOverlay(context)
                        if (!Settings.canDrawOverlays(context)) {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                            Toast.makeText(context, "请授予悬浮窗权限，授权后解压时会显示悬浮进度", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "已开启悬浮窗进度，立即生效", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        ExtractService.disableOverlay(context)
                        Toast.makeText(context, "已关闭悬浮窗进度", Toast.LENGTH_SHORT).show()
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text(if (overlayEnabled) "关闭悬浮窗进度" else "开启悬浮窗进度")
            }
        }
    }
}

internal val vivoPowerSettings: Boolean
    get() = listOf(Build.BRAND, Build.MANUFACTURER).any {
        it.equals("vivo", true) || it.equals("iQOO", true)
    }
internal const val vivoPowerHint = "如果切到网盘后通知里的检查时间停止更新，请在「后台耗电管理」中找到译盒，选择「允许后台高耗电」。这可能增加耗电。"

internal fun openBatterySettings(context: Context) {
    if (vivoPowerSettings) {
        val intent = Intent("com.vivo.abe.highpower.search.powermanageractivity")
            .setPackage("com.iqoo.powersaving")
        if (runCatching { context.startActivity(intent) }.isSuccess) return
        Toast.makeText(context, "请在系统设置的「电池 → 后台耗电管理」中找到译盒", Toast.LENGTH_LONG).show()
    }
    val pkgUri = Uri.parse("package:${context.packageName}")
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val ok = runCatching { context.startActivity(direct); true }.getOrDefault(false)
    if (!ok) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

/** 跳转到本应用的系统信息页 / 默认应用设置页，让用户手动把译盒设为默认打开方式 */
private fun openDefaultAppSettings(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val candidates = listOf(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
    )
    for (candidate in candidates) {
        val ok = runCatching {
            context.startActivity(candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (ok) return
    }
}

/** 生成一个很小的测试 ZIP，调起系统“打开方式”选择器，用户可选中译盒并设为默认 */
private fun launchDefaultAppTest(context: Context): Boolean {
    return runCatching {
        val dir = File(context.cacheDir, "open_tmp").apply { mkdirs() }
        val zip = File(dir, "default_test.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("测试.txt"))
            zos.write("译盒默认打开测试".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val uri = FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", zip
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/zip")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "选择「译盒」并设为默认"))
        true
    }.getOrDefault(false)
}
