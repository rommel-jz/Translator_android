package com.rommel.translator.watch

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.SafFileRepository
import com.rommel.translator.archive.VolumeResolver
import com.rommel.translator.prefs.FolderPrefs
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
import com.rommel.translator.prefs.RecentExtractStore
import com.rommel.translator.ui.ApkSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 顺序扫描授权目录。SAF 支持变化通知时立即检查，否则低频轮询兜底。 */
internal class DownloadMonitor(private val context: Context, val config: WatchConfig) {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val resolver = context.contentResolver
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { refresh() }
    }
    private val registered = mutableSetOf<Uri>()
    private val volumes = config.folders.associate { it.ledgerId to WatchVolumes() }
    private val catchUp = config.folders.associate { it.ledgerId to WatchCatchUp() }
    private val observerLimit = 1 + 2 * (config.folders.size +
        config.folders.count(config::recursive) * (WatchPlanner.MAX_DIRECTORIES - 1))
    // 单独监听的子目录不会计入父目录。用授权列表区分范围切换和监听中创建的新目录。
    private val scopes = if (config.folders.any(config::recursive)) {
        config.folders.groupBy { Uri.parse(it.uri).authority }.mapValues { (_, folders) ->
            folders.map { it.ledgerId }.sorted().joinToString(",")
        }
    } else emptyMap()

    fun refresh() { changes.trySend(Unit) }

    private fun listen(uri: Uri) {
        if (uri !in registered && registered.size < observerLimit) {
            runCatching {
                resolver.registerContentObserver(uri, true, observer)
                registered.add(uri)
            }
        }
    }

    suspend fun run(report: (String) -> Unit, enqueue: suspend (List<ExtractRequest>) -> Boolean) {
        try {
            // 部分下载器只通知系统下载集合。仅唤醒扫描，读取范围仍限用户选定的 SAF 目录。
            if (android.os.Build.VERSION.SDK_INT >= 29) listen(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
            val used = config.folders.mapTo(hashSetOf()) { it.ledgerId }
            WatchControl.directory(context).listFiles()?.forEach {
                currentCoroutineContext().ensureActive()
                if (WatchControl.config(context).value != config) return
                if (it.isFile && it.name !in used && !it.name.endsWith(".tmp")) it.delete()
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                if (WatchControl.config(context).value != config) return
                if (!ExtractStatus.state.value.running && ApkSession.hasReceipts(context)) {
                    ApkSession.processConfirmed(context)
                }
                val round = WatchRound()
                var issue: String? = null
                val requests = mutableListOf<ExtractRequest>()
                val excluded = exclusions()
                for (folder in config.folders) {
                    try {
                        val excludedIds = excluded[Uri.parse(folder.uri).authority].orEmpty()
                        scan(folder, excludedIds, requests, round)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: WatchLimitExceeded) {
                        issue = "${e.message}，请改选子目录 · ${folder.name}"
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
                val occupied = busy()
                WatchControl.details.value = round.details()
                val status = issue ?: if (accepted) "已提交 ${requests.size} 个新压缩包"
                    else round.status(occupied, config.folders.size)
                withContext(Dispatchers.Main.immediate) { report(status) }
                // 下载器可能每写一个分块就通知一次。合并事件，空闲时不持有唤醒锁。
                val coalesce = 3_000L
                delay(coalesce)
                withTimeoutOrNull(round.pollInterval(occupied) - coalesce) { changes.receive() }
            }
        } finally {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    private fun busy() = ExtractStatus.state.value.running || ManualCleanup.active.value ||
        ApkSession.hasReceipts(context) || PendingExtractStore.currentId(context) != null

    /** 另行授权的子树单独维护基线，不能再由父目录提交。SAF 文档 ID 只在本提供方内有效。 */
    private fun exclusions(): Map<String?, Set<String>> {
        if (scopes.isEmpty()) return emptyMap()
        val ids = mutableMapOf<String?, MutableSet<String>>()
        for (folder in config.folders) {
            val tree = Uri.parse(folder.uri)
            ids.getOrPut(tree.authority) { hashSetOf() }.add(DocumentsContract.getTreeDocumentId(tree))
        }
        for (output in RecentExtractStore.list(context)) {
            ids[Uri.parse(output.outputTreeUri).authority]?.add(output.outputDocId)
        }
        return ids
    }

    private suspend fun scan(
        folder: WatchFolder, excluded: Set<String>, requests: MutableList<ExtractRequest>, round: WatchRound
    ) {
        val ledger = WatchControl.ledger(context, folder)
        val tree = Uri.parse(folder.uri)
        val root = DocumentsContract.getTreeDocumentId(tree)
        val recursive = config.recursive(folder)
        val scan = WatchPlanner.scan(root, recursive, excluded) { parent, remaining, add ->
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            listen(children)
            listWatchFiles(context, children, maxFiles = remaining, onDirectory = add, listen = ::listen)
        }
        val groups = scan.groups.filterNot { ManualZipOutputs.contains(tree.authority, it) }
        val volumeCheck = volumes.getValue(folder.ledgerId)
        volumeCheck.retain(groups)
        currentCoroutineContext().ensureActive()
        if (WatchControl.config(context).value != config) return
        // 每批只使用一个目录的安装和清理策略。仅提醒目录不读取密码，也不需要输出目录。
        val notifyOnly = folder.rules.notifyOnly
        val roots = if (recursive) scopes[tree.authority].orEmpty() else ""
        val scope = if (folder.epoch.isEmpty()) roots else "${folder.epoch}:$roots"
        fun openPart(part: WatchFile): ParcelFileDescriptor.AutoCloseInputStream? {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, part.id)
            return resolver.openFileDescriptor(uri, "r")?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
        }
        var checks = 0
        val candidates = round.candidates(scan.copy(groups = groups), ledger, scope, System.currentTimeMillis(),
            busy = busy() || (!notifyOnly && requests.isNotEmpty()),
            catchUp = if (notifyOnly) null else catchUp.getValue(folder.ledgerId),
            cleanupSince = folder.cleanupSince,
            checkRecent = WatchControl.recentRequested(),
            verified = { group ->
                checks++ < 64 && volumeCheck.complete(group) { index -> openPart(group.parts[index]) }
            })
        if (candidates.isEmpty()) return
        val useDefault = !notifyOnly && config.defaultOutput(folder)
        val output = if (useDefault) Uri.parse(requireNotNull(FolderPrefs.defaultFolder(context))) else tree
        val ignored = mutableListOf<String>()
        val reminders = mutableListOf<WatchGroup>()
        var probed = 0
        // 已齐的标准包优先交给解压器，避免先等大视频的内容探测或复制。
        for (group in candidates.sortedBy { it.format == ArchiveFormat.UNKNOWN }) {
            currentCoroutineContext().ensureActive()
            if ((!notifyOnly && requests.size >= 32) || busy()) break
            if (group.format == ArchiveFormat.UNKNOWN && (requests.isNotEmpty() || probed >= 32)) continue
            val uris = group.parts.map { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            val missing = volumeCheck.needsMore(group) { index -> openPart(group.parts[index]) }
            if (missing) {
                round.waitForVolumes(group)
                continue
            }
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
            if (notifyOnly) {
                reminders.add(group)
                continue
            }
            requests += ExtractRequest(
                archiveName = group.name,
                format = format,
                volumeUris = uris,
                password = PasswordVault.passwordFor(context, group.name),
                outputTreeUri = output,
                outputFolderName = VolumeResolver.baseName(group.name) + "_extracted",
                outputParentDocId = group.parentDocId.takeUnless { useDefault || it == root },
                allowAutoInstall = WatchControl.allowInstall(context, folder.token),
                watchParentDocId = group.parentDocId,
                watchToken = folder.token,
                watchKeepFiles = group.keepFiles,
                watchFingerprint = group.fingerprint
            )
        }
        if (reminders.isNotEmpty() && WatchControl.config(context).value == config) {
            currentCoroutineContext().ensureActive()
            WatchReminder.post(context, folder, root, reminders)
            ignored += reminders.map { it.fingerprint }
        }
        if (ignored.isNotEmpty()) {
            ledger.markHandled(ignored)
            round.handled(ignored.size)
        }
    }
}

internal suspend fun listWatchFiles(
    context: Context,
    children: Uri,
    onlyGroup: String? = null,
    maxFiles: Int = WatchLedger.MAX_FILES,
    onDirectory: ((String, String) -> Unit)? = null,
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
            val name = it.getString(1) ?: continue
            val id = it.getString(0) ?: error("文件缺少文档标识")
            if (it.getString(2) == Document.MIME_TYPE_DIR) {
                onDirectory?.invoke(id, name)
                continue
            }
            if (onlyGroup != null && !WatchPlanner.matchesKey(name, onlyGroup)) continue
            if (files.size >= maxFiles) throw WatchLimitExceeded("文件太多")
            val partial = !it.isNull(5) && it.getInt(5) and Document.FLAG_PARTIAL != 0
            files += WatchFile(id, name, if (partial || it.isNull(3)) 0 else it.getLong(3), if (it.isNull(4)) 0 else it.getLong(4))
        }
    }
    return files
}
