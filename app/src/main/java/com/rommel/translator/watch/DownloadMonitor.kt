package com.rommel.translator.watch

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
import com.rommel.translator.ui.ApkSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 顺序扫描授权目录的直接子文件。SAF 支持变化通知时立即检查，否则低频轮询兜底。 */
internal class DownloadMonitor(private val context: Context, val config: WatchConfig) {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val resolver = context.contentResolver
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { refresh() }
    }
    private val registered = mutableSetOf<Uri>()

    fun refresh() { changes.trySend(Unit) }

    private fun listen(uri: Uri) {
        if (uri !in registered && registered.size < config.folders.size * 2) {
            runCatching {
                resolver.registerContentObserver(uri, true, observer)
                registered.add(uri)
            }
        }
    }

    suspend fun run(enqueue: (List<ExtractRequest>) -> Boolean) {
        try {
            val used = config.folders.mapTo(hashSetOf()) { it.token }
            WatchControl.directory(context).listFiles()?.forEach {
                if (it.isFile && it.name !in used && !it.name.endsWith(".tmp")) it.delete()
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                if (WatchControl.config(context).value != config) return
                var waiting = false
                var issue: String? = null
                val requests = mutableListOf<ExtractRequest>()
                for (folder in config.folders) {
                    try {
                        val result = scan(folder, requests)
                        waiting = waiting || result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: TooManyFiles) {
                        issue = "文件太多，请改选子目录 · ${folder.name}"
                    } catch (_: Exception) {
                        issue = "无法读取，请检查授权 · ${folder.name}"
                    }
                }
                currentCoroutineContext().ensureActive()
                if (WatchControl.config(context).value != config) return
                val accepted = requests.isNotEmpty() && withContext(Dispatchers.Main.immediate) {
                    WatchControl.config(context).value == config && !busy() && enqueue(requests)
                }
                currentCoroutineContext().ensureActive()
                WatchControl.status.value = issue ?: when {
                    accepted -> "已提交 ${requests.size} 个新压缩包"
                    waiting && busy() -> "新下载将在当前操作结束后处理"
                    waiting -> "等待下载完成 · 正在核对文件"
                    else -> "监听 ${config.folders.size} 个文件夹 · 等待新下载"
                }
                // 下载器可能每写一个分块就通知一次。合并事件，空闲时不持有唤醒锁。
                delay(3_000)
                withTimeoutOrNull(if (waiting) 7_000 else 87_000) { changes.receive() }
            }
        } finally {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    private fun busy() = ExtractStatus.state.value.running || ManualCleanup.active.value ||
        ApkSession.busy.value || PendingExtractStore.currentId(context) != null

    private suspend fun scan(folder: WatchFolder, requests: MutableList<ExtractRequest>): Boolean {
        val ledger = WatchControl.ledger(context, folder)
        if (busy() && ledger.initialized()) return false
        val tree = Uri.parse(folder.uri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        listen(children)
        val groups = WatchPlanner.groups(listWatchFiles(context, children, listen = ::listen))
        val now = System.currentTimeMillis()
        val marks = ledger.observe(groups, now)
        if (marks.values.none { !it.handled }) return false
        if (busy()) return true
        val output = if (config.useDefault) Uri.parse(requireNotNull(FolderPrefs.defaultFolder(context))) else tree
        val ignored = mutableListOf<String>()
        var probed = 0
        var waiting = false
        for (group in groups) {
            currentCoroutineContext().ensureActive()
            val mark = marks.getValue(group.fingerprint)
            if (mark.handled) continue
            if (!WatchPlanner.ready(mark, now) || requests.size >= 32 || busy()) {
                waiting = true
                continue
            }
            if (group.parts.size == 1 && group.format == ArchiveFormat.UNKNOWN && probed >= 32) {
                waiting = true
                continue
            }
            val uris = group.parts.map { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            val format = if (group.format == ArchiveFormat.UNKNOWN && group.parts.size == 1) {
                // 每轮仅探测少量新文件，避免同时打开大量视频、图片或说明文档。
                probed++
                val detected = SafFileRepository.detectMediaArchive(context, uris.first(), group.parts.first().name)
                if (detected == null) {
                    ignored += group.fingerprint
                    continue
                }
                detected
            } else group.format
            requests += ExtractRequest(
                archiveName = group.name,
                format = format,
                volumeUris = uris,
                password = PasswordVault.passwordFor(context, group.name),
                outputTreeUri = output,
                outputFolderName = VolumeResolver.baseName(group.name) + "_extracted",
                watchToken = folder.token,
                watchFingerprint = group.fingerprint
            )
        }
        if (ignored.isNotEmpty()) ledger.markHandled(ignored)
        return waiting || requests.isNotEmpty()
    }
}

private class TooManyFiles : Exception()

internal suspend fun listWatchFiles(
    context: Context,
    children: Uri,
    onlyGroup: String? = null,
    listen: (Uri) -> Unit = {}
): List<WatchFile> {
    val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
    val files = ArrayList<WatchFile>()
    val coroutine = currentCoroutineContext()
    val cursor = context.contentResolver.query(children, projection, null, null, null) ?: error("目录暂不可用")
    cursor.use {
        it.notificationUri?.let(listen)
        check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
            !it.extras.containsKey(DocumentsContract.EXTRA_ERROR))
        while (it.moveToNext()) {
            coroutine.ensureActive()
            if (it.getString(2) == Document.MIME_TYPE_DIR) continue
            val name = it.getString(1) ?: continue
            if (onlyGroup != null && WatchPlanner.groupKey(name) != onlyGroup) continue
            val id = it.getString(0) ?: error("文件缺少文档标识")
            if (files.size >= WatchLedger.MAX_FILES) throw TooManyFiles()
            val partial = !it.isNull(5) && it.getInt(5) and Document.FLAG_PARTIAL != 0
            files += WatchFile(id, name, if (partial || it.isNull(3)) 0 else it.getLong(3), if (it.isNull(4)) 0 else it.getLong(4))
        }
    }
    return files
}
