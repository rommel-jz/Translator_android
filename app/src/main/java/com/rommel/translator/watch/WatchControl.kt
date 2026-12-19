package com.rommel.translator.watch

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.TrackedFile
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.service.ExtractService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal object WatchControl {
    private var current: MutableStateFlow<WatchConfig>? = null
    val status = MutableStateFlow("")

    private fun prefs(context: Context) = context.getSharedPreferences("download_watch", Context.MODE_PRIVATE)

    fun treeKey(folder: WatchFolder): Pair<String?, String> {
        val tree = Uri.parse(folder.uri)
        return tree.authority to DocumentsContract.getTreeDocumentId(tree)
    }

    @Synchronized
    fun config(context: Context): StateFlow<WatchConfig> {
        current?.let { return it }
        val saved = runCatching {
            val prefs = prefs(context)
            val array = JSONArray(prefs.getString("folders", "[]"))
            val folders = (0 until array.length()).map {
                val f = array.getJSONObject(it)
                val token = UUID.fromString(f.getString("token")).toString()
                val rules = WatchRules.read(f::opt)
                WatchFolder(f.getString("uri"), f.getString("name"), token, rules,
                    UUID.fromString(f.optString("ledgerId", token)).toString())
            }.distinctBy(::treeKey)
            WatchConfig(prefs.getBoolean("enabled", false) && folders.isNotEmpty(), folders,
                prefs.getBoolean("useDefault", false), prefs.getBoolean("includeSubfolders", false))
        }.getOrDefault(WatchConfig())
        return MutableStateFlow(saved).also { current = it }
    }

    /** 在前台由用户开启。重新启用时更换记录，关闭期间下载的文件不会自动处理。 */
    fun save(context: Context, config: WatchConfig, dispatch: Boolean = true) {
        val before = this.config(context).value
        val enabled = config.enabled && config.folders.isNotEmpty()
        val next = config.copy(enabled = enabled, folders = config.folders.distinctBy(::treeKey)).prepared(before)
        val array = JSONArray()
        for (folder in next.folders) {
            val rules = folder.rules
            array.put(JSONObject().put("uri", folder.uri).put("name", folder.name).put("token", folder.token)
                .put("ledgerId", folder.ledgerId).put("useDefault", rules.useDefault)
                .put("recursive", rules.includeSubfolders).put("notifyOnly", rules.notifyOnly)
                .put("install", rules.install).put("allowCleanup", rules.allowCleanup))
        }
        prefs(context).edit().putString("folders", array.toString()).putBoolean("enabled", enabled)
            .putBoolean("useDefault", config.useDefault)
            .putBoolean("includeSubfolders", config.includeSubfolders).apply()
        current!!.value = next
        if (!enabled) WatchInstallOffer.clear(context)
        if (next != before) WatchReminder.clearChanged(context, before, next)
        if (enabled || before.enabled) {
            status.value = if (enabled) "正在检查下载目录…" else ""
            if (dispatch) ExtractService.configureWatch(context, enabled)
        }
    }

    fun checkNow(context: Context) {
        if (config(context).value.enabled) ExtractService.configureWatch(context, true)
    }

    fun allowCleanup(context: Context, token: String?) = config(context).value.allowCleanup(token)

    fun allowInstall(context: Context, token: String?) =
        config(context).value.allowInstall(token, ExtractionOptions.enabled(context, ExtractionOptions.INSTALL))

    /** 只复用文件列表里的元数据，不重新打开原包。元数据缺失时允许常规提取，禁止自动清理。 */
    fun manualFingerprint(files: List<WatchFile>): String =
        if (files.isEmpty() || files.any { it.id.isBlank() || it.size <= 0 || it.modified <= 0 }) ""
        else WatchPlanner.fingerprint(files)

    fun checkManual(expected: String?, current: List<WatchFile>) {
        if (expected.isNullOrEmpty() || current.isEmpty() || current.any { it.modified <= 0 }) return
        check(WatchPlanner.fingerprint(current) == expected) { "排队期间原包或分卷发生变化，已保留文件，请重新选择" }
    }

    fun refreshFingerprint(expected: String?, previous: List<String>, files: List<WatchFile>): String? {
        if (expected.isNullOrEmpty()) return expected
        val ids = previous.toHashSet()
        val originals = files.filter { it.id in ids }
        checkManual(expected, originals)
        return manualFingerprint(files)
    }

    suspend fun refreshManualVolumes(context: Context, request: ExtractRequest): ExtractRequest {
        val key = request.manualVolumeKey ?: return request
        if (request.watchToken != null) return request
        val tree = request.volumeUris.first()
        val parent = request.outputParentDocId ?: DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val previous = request.volumeUris.map(DocumentsContract::getDocumentId)
        val files = listWatchFiles(context, children, key)
        val ids = WatchPlanner.retryVolumeIds(previous, files)
        return request.copy(
            volumeUris = ids.map { DocumentsContract.buildDocumentUriUsingTree(tree, it) },
            manualFingerprint = refreshFingerprint(request.manualFingerprint, previous, files)
        )
    }

    fun directory(context: Context) = File(context.noBackupFilesDir, "download_watch")
    fun ledger(context: Context, folder: WatchFolder) = WatchLedger(File(directory(context), folder.ledgerId))

    private fun watchFiles(sources: List<TrackedFile>) = sources.map {
        WatchFile(DocumentsContract.getDocumentId(Uri.parse(it.uri)), it.name, it.size, it.modified)
    }

    private fun fingerprint(sources: List<TrackedFile>) = WatchPlanner.fingerprint(watchFiles(sources))

    /** 排队后可能换文件、移除目录或关闭监听。核对不通过时不能继续写出、安装或自动清理。 */
    suspend fun verify(
        context: Context, request: ExtractRequest, sources: List<TrackedFile>, checkGroup: Boolean = true
    ) {
        val token = request.watchToken
        if (token == null) {
            if (!request.manualFingerprint.isNullOrEmpty() && sources.size == request.volumeUris.size) {
                checkManual(request.manualFingerprint, watchFiles(sources))
            }
            return
        }
        val config = config(context).value
        val folder = checkNotNull(config.extractionFolder(token)) { "监听已停止或目录规则已更新，已保留原包" }
        val tree = Uri.parse(folder.uri)
        val root = DocumentsContract.getTreeDocumentId(tree)
        val parent = request.watchParentDocId ?: root
        check(parent == root || config.recursive(folder)) { "已停止监听子文件夹" }
        check(sources.isNotEmpty() && sources.size == request.volumeUris.size && fingerprint(sources) == request.watchFingerprint) {
            "下载文件发生变化，将在稳定后重新检查"
        }
        if (checkGroup) {
            // 输出到默认文件夹时仍然只在源文件所在的那一层核对分卷。
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            val key = WatchPlanner.groupKey(sources.first().name)
            val current = WatchPlanner.groups(listWatchFiles(context, uri, key)).singleOrNull()
            check(current?.fingerprint == request.watchFingerprint) { "分卷有变化或仍在下载，已保留原包" }
        }
    }

    /** 恢复队列时也补记整批，避免入队后进程中断导致重复调度。 */
    fun noteQueued(context: Context, requests: List<ExtractRequest>) {
        for (folder in config(context).value.folders) {
            val ids = requests.filter { it.watchToken == folder.token }.mapNotNull { it.watchFingerprint }
            if (ids.isNotEmpty()) ledger(context, folder).markHandled(ids)
        }
    }

    /** 用户在稳定等待期间手动处理同一组时，不再安排第二次自动解压。 */
    fun noteManual(context: Context, sources: List<TrackedFile>) {
        val config = config(context).value
        if (!config.enabled || sources.isEmpty()) return
        val source = Uri.parse(sources.first().uri)
        val id = fingerprint(sources)
        for (folder in config.folders) {
            if (Uri.parse(folder.uri).authority == source.authority) {
                ledger(context, folder).markHandled(listOf(id))
            }
        }
    }
}
