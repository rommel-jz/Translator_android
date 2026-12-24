package com.rommel.translator.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import com.rommel.translator.watch.WatchFolder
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
    var allowFolder by remember(watch) { mutableStateOf<WatchFolder?>(null) }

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
            val folders = watch.folders.filterNot { it.rules.notifyOnly }
            if (watch.enabled && folders.isNotEmpty()) {
                val allowed = folders.count { watch.allowCleanup(it.token) }
                val hint = when {
                    allowed == 0 -> "监听目录尚未允许清理，安装成功也会保留原包和解出的文件。"
                    allowed == folders.size -> "自动解压的目录均已允许按全局设置清理。"
                    else -> "$allowed 个监听目录已允许清理，其余 ${folders.size - allowed} 个保留原件。"
                }
                HorizontalDivider()
                Text(hint,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 10.dp))
                if (cleanupEnabled || deleteSources) {
                    folders.filterNot { it.rules.allowCleanup }.forEach { folder ->
                        TextButton(onClick = { allowFolder = folder }) {
                            Text("允许清理「${folder.name}」的新下载")
                        }
                    }
                }
            }
        }
    }
    allowFolder?.let { folder ->
        val scopeName = folder.name + if (watch.recursive(folder)) "（含子目录）" else ""
        val action = when {
            deleteSources && cleanupEnabled -> "完整解压后立即删除原包和分卷，安装成功后再删除解出的文件"
            deleteSources -> "完整解压后立即删除原包和分卷"
            else -> "安装成功后删除原包、分卷和解出的文件"
        }
        AlertDialog(
            onDismissRequest = { allowFolder = null },
            title = { Text("允许此目录自动清理？") },
            text = {
                Text("「$scopeName」将跟随当前和以后的全局设置。按当前设置，$action。原包包括用作压缩包的图片、视频和文档。删除无法撤销。\n\n仅对新下载生效，目录中已有的文件不会补删。")
            },
            confirmButton = {
                TextButton(onClick = {
                    allowFolder = null
                    if (WatchControl.config(context).value == watch) {
                        WatchControl.save(context, watch.copy(folders = watch.folders.map {
                            if (it == folder) it.copy(rules = it.rules.copy(allowCleanup = true)) else it
                        }))
                    }
                }) { Text("允许清理") }
            },
            dismissButton = { TextButton(onClick = { allowFolder = null }) { Text("取消") } }
        )
    }
    if (confirmDeleteSources) {
        AlertDialog(
            onDismissRequest = { confirmDeleteSources = false },
            title = { Text("解压后立即删除原包？") },
            text = { Text("完整解压成功后立即删除原包和分卷，包括作为压缩包使用的图片、视频或文档。外部分享和允许清理的监听目录也适用。勾选提取会保留原包。删除无法撤销。") },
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
            text = { Text(if (deleteSources) "安装成功后还会删除本次解出的 APK、说明等文件。只对完整解压和允许清理的监听目录生效。删除无法撤销。"
                else "安装成功后删除本次完整解出的文件、原包和全部分卷，包括用作压缩包的图片、视频或文档。勾选提取不自动清理。监听目录需单独允许清理。删除无法撤销。") },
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
                    "解压成功的密码会自动记住，下次自动填入",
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
                "切到后台或锁屏会继续解压；小米/澎湃建议把省电策略设为「无限制」并允许自启动。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { openBatterySettings(context) },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text("关闭电池优化")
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

private fun openBatterySettings(context: Context) {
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
