package com.rommel.translator.ui

import android.content.Context
import android.os.ParcelFileDescriptor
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rommel.translator.archive.ArchiveFile
import com.rommel.translator.archive.CleanupDocuments
import com.rommel.translator.archive.StorageCheck
import com.rommel.translator.archive.ZipIntegrity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

private sealed interface Inspection {
    data class Reading(val path: String = "", val done: Long = 0, val total: Long = 0) : Inspection
    data class Passed(val count: Int, val bytes: Long) : Inspection
    data class Failed(val reason: String, val checked: Boolean = false) : Inspection
}

/** 只打开原文档，不启动解压服务，也不申请输出目录或登记清理任务。 */
private fun inspectZip(
    context: Context, archive: ArchiveFile, checkActive: () -> Unit, report: (Inspection.Reading) -> Unit
): Inspection.Passed {
    val uri = archive.uri
    val original = CleanupDocuments.snapshot(context, uri) ?: error("无法核对原包，请刷新文件夹后重试")
    check(original.size > 0) { "文件为空，无法读取 ZIP 目录" }
    fun open() = ParcelFileDescriptor.AutoCloseInputStream(
        context.contentResolver.openFileDescriptor(uri, "r") ?: error("无法读取原包")
    )

    var nextUpdate = 0L
    val result = open().use { stream ->
        check(stream.channel.size() == original.size) { "无法随机读取此文件，或文件大小已变化" }
        ZipIntegrity.check(stream.channel, checkActive) { path, done, total ->
            val now = SystemClock.elapsedRealtime()
            if (now >= nextUpdate) {
                nextUpdate = now + 120
                report(Inspection.Reading(path, done, total))
            }
        }
    }
    // 文件管理器可能在检测期间用同名的新文件替换了原文件，旧句柄仍指向旧数据。
    checkActive()
    check(open().use { result.matches(it.channel, checkActive) } &&
        CleanupDocuments.snapshot(context, uri) == original) { "检测期间原包发生变化，请刷新后重新检测" }
    return Inspection.Passed(result.fileCount, result.bytes)
}

@Composable
internal fun ZipIntegrityDialog(archive: ArchiveFile, onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    // 退出对话框即取消协程。每段解码都检查取消标记，两个输入流由 use 关闭。
    val status by produceState<Inspection>(Inspection.Reading(), archive) {
        value = try {
            withContext(Dispatchers.IO) {
                inspectZip(context, archive, { ensureActive() }) { value = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ZipIntegrity.CheckFailed) {
            Inspection.Failed(e.message ?: "ZIP 校验失败", checked = true)
        } catch (_: FileNotFoundException) {
            Inspection.Failed("找不到原包，请确认文件未移动并刷新文件夹")
        } catch (_: SecurityException) {
            Inspection.Failed("无法读取原包，请重新授权所在文件夹")
        } catch (e: Exception) {
            Inspection.Failed(e.message?.takeIf { it.isNotBlank() } ?: "无法读取 ZIP，请检查文件是否下载完整")
        }
    }
    val current = status
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Text(when (current) {
                is Inspection.Reading -> "正在检测 ZIP"
                is Inspection.Passed -> "检测通过"
                is Inspection.Failed -> if (current.checked) "检测未通过" else "未完成检测"
            })
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(archive.name, style = MaterialTheme.typography.titleSmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                when (current) {
                    is Inspection.Reading -> {
                        if (current.total > 0) {
                            val fraction = (current.done.toDouble() / current.total).coerceIn(0.0, 1.0)
                            LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                            Text("${(fraction * 100).toInt()}% · ${StorageCheck.size(current.done)} / ${StorageCheck.size(current.total)}")
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(current.path.ifEmpty { "读取 ZIP 目录…" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    is Inspection.Passed -> Text("已核对 ZIP 目录和 ${current.count} 个文件，共 ${StorageCheck.size(current.bytes)}。")
                    is Inspection.Failed -> SelectionContainer {
                        Text(current.reason, color = MaterialTheme.colorScheme.error)
                    }
                }
                Text("只读取原包，不写出文件，也不会触发自动清理。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text(if (current is Inspection.Reading) "取消检测" else "关闭") }
        }
    )
}
