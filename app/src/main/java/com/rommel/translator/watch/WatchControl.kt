package com.rommel.translator.watch

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.TrackedFile
import com.rommel.translator.service.ExtractService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class WatchFolder(val uri: String, val name: String, val token: String = UUID.randomUUID().toString())
internal data class WatchConfig(
    val enabled: Boolean = false,
    val folders: List<WatchFolder> = emptyList(),
    val useDefault: Boolean = false
)

internal object WatchControl {
    private var current: MutableStateFlow<WatchConfig>? = null
    val status = MutableStateFlow("")

    private fun prefs(context: Context) = context.getSharedPreferences("download_watch", Context.MODE_PRIVATE)

    @Synchronized
    fun config(context: Context): StateFlow<WatchConfig> {
        current?.let { return it }
        val saved = runCatching {
            val prefs = prefs(context)
            val array = JSONArray(prefs.getString("folders", "[]"))
            val folders = (0 until array.length()).map {
                val f = array.getJSONObject(it)
                WatchFolder(f.getString("uri"), f.getString("name"), UUID.fromString(f.getString("token")).toString())
            }
            WatchConfig(prefs.getBoolean("enabled", false) && folders.isNotEmpty(), folders,
                prefs.getBoolean("useDefault", false))
        }.getOrDefault(WatchConfig())
        return MutableStateFlow(saved).also { current = it }
    }

    /** 在前台由用户开启。重新启用时更换记录，关闭期间下载的文件不会自动处理。 */
    fun save(context: Context, config: WatchConfig, dispatch: Boolean = true) {
        val before = this.config(context).value
        val enabled = config.enabled && config.folders.isNotEmpty()
        val folders = config.folders.distinctBy { it.uri }.map { folder ->
            if (enabled && !before.enabled) folder.copy(token = UUID.randomUUID().toString()) else folder
        }
        val next = config.copy(enabled = enabled, folders = folders)
        val array = JSONArray()
        for (folder in folders) {
            array.put(JSONObject().put("uri", folder.uri).put("name", folder.name).put("token", folder.token))
        }
        prefs(context).edit().putString("folders", array.toString()).putBoolean("enabled", enabled)
            .putBoolean("useDefault", config.useDefault).apply()
        current!!.value = next
        if (!enabled) WatchInstallOffer.clear(context)
        if (enabled || before.enabled) {
            status.value = if (enabled) "正在检查下载目录…" else ""
            if (dispatch) ExtractService.configureWatch(context, enabled)
        }
    }

    fun checkNow(context: Context) {
        if (config(context).value.enabled) ExtractService.configureWatch(context, true)
    }

    fun directory(context: Context) = File(context.noBackupFilesDir, "download_watch")
    fun ledger(context: Context, folder: WatchFolder) = WatchLedger(File(directory(context), folder.token))

    private fun fingerprint(sources: List<TrackedFile>) = WatchPlanner.fingerprint(sources.map {
        WatchFile(DocumentsContract.getDocumentId(Uri.parse(it.uri)), it.name, it.size, it.modified)
    })

    /** 排队后可能换文件、移除目录或关闭监听。核对不通过时不能继续写出、安装或自动清理。 */
    suspend fun verify(
        context: Context, request: ExtractRequest, sources: List<TrackedFile>, checkGroup: Boolean = true
    ) {
        val token = request.watchToken ?: return
        val config = config(context).value
        val folder = config.folders.firstOrNull { it.token == token }
        check(config.enabled && folder != null) { "该文件夹已停止监听" }
        check(sources.isNotEmpty() && sources.size == request.volumeUris.size && fingerprint(sources) == request.watchFingerprint) {
            "下载文件发生变化，将在稳定后重新检查"
        }
        if (checkGroup) {
            val tree = Uri.parse(folder.uri)
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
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
