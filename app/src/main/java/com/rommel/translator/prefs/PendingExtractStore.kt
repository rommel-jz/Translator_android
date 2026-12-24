package com.rommel.translator.prefs

import android.content.Context
import android.net.Uri
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.BatchProgress
import com.rommel.translator.archive.EntrySelection
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.PreviewEntry
import com.rommel.translator.archive.SourceCleanup
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Intent 仅携带任务 ID。队列清单与进度分别存放，只在追加或调整顺序时重写清单。 */
internal object PendingExtractStore {
    private const val LEGACY = "single"
    private fun store(context: Context) = context.getSharedPreferences("extract_pending", Context.MODE_PRIVATE)
    private fun cursor(context: Context) = context.getSharedPreferences("extract_cursor", Context.MODE_PRIVATE)

    data class Batch(
        val requests: List<ExtractRequest>, val progress: BatchProgress,
        val deleteSources: Boolean, val cleanupAfterInstall: Boolean, val retry: Boolean
    )
    fun isWatched(context: Context) = store(context).getBoolean("watched", false)

    fun currentId(context: Context): String? {
        val prefs = store(context)
        return if (prefs.contains("pending")) prefs.getString("id", LEGACY) else null
    }

    /** 单独记录数量，部分清单缺失或被截断时拒绝恢复，不能回退为整包解压。 */
    internal fun checkedSelection(count: Int, entries: List<PreviewEntry>?): List<PreviewEntry>? {
        if (count == 0 && entries == null) return null
        require(entries != null && entries.size == count) { "所选文件清单不完整，请重新预览" }
        EntrySelection(entries)
        return entries
    }

    internal fun selectionFields(entry: PreviewEntry): Map<String, Any> = buildMap {
        put("name", entry.name)
        put("size", entry.size)
        put("index", entry.index)
        entry.zipCrc32?.let { put("zipCrc32", it) }
    }

    /** Android JSON 按数值大小返回 Int 或 Long。旧清单没有校验值时仍按原来的三个字段核对。 */
    internal fun readSelectedEntry(field: (String) -> Any?): PreviewEntry {
        fun number(value: Any?): Long = when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> error("所选文件大小或校验值无效")
        }
        return PreviewEntry(
            field("name") as? String ?: error("所选文件名称无效"), number(field("size")),
            index = field("index") as? Int ?: error("所选文件序号无效"),
            zipCrc32 = field("zipCrc32")?.let(::number)
        )
    }

    private fun JSONObject.readSelection(strict: Boolean): List<PreviewEntry>? {
        if (!strict && !has("selectionCount") && !has("selected")) return null
        val count = get("selectionCount") as? Int ?: error("所选文件数量无效")
        val entries = if (!has("selected")) null else {
            val array = getJSONArray("selected")
            require(array.length() in 1..PreviewEntry.MAX_SELECTED && array.length() == count) {
                "所选文件清单不完整，请重新预览"
            }
            List(count) { i -> readSelectedEntry(array.getJSONObject(i)::opt) }
        }
        return checkedSelection(count, entries)
    }

    internal fun decodeRequest(obj: JSONObject, strict: Boolean = true, watchCleanupPolicy: Boolean = true): ExtractRequest {
        val volumes = obj.getJSONArray("volumes")
        require(volumes.length() > 0)
        return ExtractRequest(
            archiveName = obj.getString("archiveName"),
            format = ArchiveFormat.valueOf(obj.getString("format")),
            volumeUris = (0 until volumes.length()).map { Uri.parse(volumes.getString(it)) },
            password = obj.optString("password").takeIf { it.isNotEmpty() },
            outputTreeUri = Uri.parse(obj.getString("outputTreeUri")),
            outputFolderName = obj.getString("outputFolderName"),
            outputParentDocId = obj.optString("outputParentDocId").takeIf { it.isNotEmpty() },
            allowAutoInstall = obj.optBoolean("allowAutoInstall", false),
            watchToken = obj.optString("watchToken").takeIf { it.isNotEmpty() },
            watchFingerprint = obj.optString("watchFingerprint").takeIf { it.isNotEmpty() },
            watchParentDocId = obj.optString("watchParentDocId").takeIf { it.isNotEmpty() },
            watchKeepFiles = obj.optBoolean("watchKeepFiles", false) ||
                obj.has("watchToken") && !watchCleanupPolicy,
            manualVolumeKey = obj.optString("manualVolumeKey").takeIf { it.isNotEmpty() },
            manualFingerprint = if (obj.has("manualFingerprint")) obj.getString("manualFingerprint") else null,
            selected = obj.readSelection(strict)
        )
    }

    private fun encode(requests: List<ExtractRequest>): String {
        require(requests.isNotEmpty())
        val array = JSONArray()
        requests.forEach { request ->
            require(request.volumeUris.isNotEmpty())
            array.put(encodeRequest(request))
        }
        return array.toString()
    }

    internal fun encodeRequest(request: ExtractRequest) = JSONObject().apply {
        put("archiveName", request.archiveName)
        put("format", request.format.name)
        put("volumes", JSONArray(request.volumeUris.map(Uri::toString)))
        put("password", request.password)
        put("outputTreeUri", request.outputTreeUri.toString())
        put("outputFolderName", request.outputFolderName)
        put("outputParentDocId", request.outputParentDocId)
        put("allowAutoInstall", request.allowAutoInstall)
        put("watchToken", request.watchToken)
        put("watchFingerprint", request.watchFingerprint)
        put("watchParentDocId", request.watchParentDocId)
        put("watchKeepFiles", request.watchKeepFiles)
        put("manualVolumeKey", request.manualVolumeKey)
        put("manualFingerprint", request.manualFingerprint)
        val count = request.selected?.size ?: 0
        put("selectionCount", count)
        checkedSelection(count, request.selected)?.let { entries ->
            val files = JSONArray()
            for (entry in entries) {
                files.put(JSONObject(selectionFields(entry)))
            }
            put("selected", files)
        }
    }

    /** SharedPreferences 写盘失败后内存仍可能已更新。停止任务并撤销待办，避免按旧进度重跑。 */
    internal fun persistOrAbort(write: () -> Boolean, discard: () -> Unit) {
        val saved = try { write() } catch (_: Exception) { false }
        if (!saved) {
            discard()
            error("无法保存解压队列，已停止处理。请检查手机剩余空间")
        }
    }

    @Synchronized
    fun save(
        context: Context, requests: List<ExtractRequest>, retry: Boolean = false,
        resumed: PendingPassword? = null
    ): String {
        check(currentId(context) == null) { "已有未完成的解压队列，请先继续或取消原任务" }
        val id = UUID.randomUUID().toString()
        val pending = encode(requests)
        persistOrAbort({
            store(context).edit().putString("pending", pending).putString("id", id)
                .putBoolean("watchCleanupPolicy", true)
                .putBoolean("selectionCounts", true)
                .putBoolean("watched", requests.any { it.watchToken != null })
                .putBoolean("retry", retry)
                .putBoolean("deleteSources", SourceCleanup.enabled(context) && resumed?.deleteSources != false)
                .putBoolean("cleanupAfterInstall", InstallCleanup.enabled(context) && resumed?.cleanupAfterInstall != false)
                .commit()
        }) { clear(context, id) }
        return id
    }

    @Synchronized
    fun updateRequests(context: Context, id: String, requests: List<ExtractRequest>): Boolean = try {
        currentId(context) == id && store(context).edit().putString("pending", encode(requests)).commit()
    } catch (_: Exception) {
        false
    }

    /** 同一批次仅允许调整当前位置之后的任务，以批次和序号隔离不同压缩包。 */
    fun zipCheckpoint(context: Context, id: String, index: Int) =
        File(context.noBackupFilesDir, "zip_progress/$id-$index.bin")

    private fun readProgress(context: Context, id: String): BatchProgress {
        val saved = cursor(context)
        if (saved.getString("id", null) != id) return BatchProgress()
        val details = JSONArray(saved.getString("details", "[]"))
        return BatchProgress(
            saved.getInt("completed", 0), saved.getInt("failed", 0), saved.getInt("partial", 0),
            (0 until details.length()).map { details.getString(it) },
            saved.getString("retryState", "").orEmpty()
        )
    }

    private fun writeProgress(context: Context, id: String, progress: BatchProgress): Boolean =
        cursor(context).edit().putString("id", id).putInt("completed", progress.completed)
            .putInt("failed", progress.failed).putInt("partial", progress.partial)
            .putString("retryState", progress.retryState)
            .putString("details", JSONArray(progress.details).toString()).commit()

    /** 先记取消再通知正在写入的任务。ZIP 日志留到解码器停止后，由 checkpoint 或 clear 回收。 */
    @Synchronized
    fun cancelCurrent(context: Context, id: String, index: Int): Boolean = try {
        currentId(context) == id && readProgress(context, id).let { previous ->
            previous.cancelCurrent(index) { skipped ->
                val written = writeProgress(context, id, skipped)
                if (!written) writeProgress(context, id, previous)
                written
            }
        }
    } catch (_: Exception) {
        false
    }

    @Synchronized
    fun checkpoint(context: Context, id: String, progress: BatchProgress) {
        check(currentId(context) == id) { "解压队列已变化，已停止处理" }
        persistOrAbort({ writeProgress(context, id, progress) }) { clear(context, id) }
        zipCheckpoint(context, id, progress.completed).delete()
    }

    @Synchronized
    fun load(context: Context, id: String): Batch? {
        if (currentId(context) != id) return null
        val prefs = store(context)
        val raw = prefs.getString("pending", null) ?: return null
        val strict = prefs.getBoolean("selectionCounts", false)
        val array = if (id == LEGACY && raw.trimStart().startsWith("{")) JSONArray().put(JSONObject(raw)) else JSONArray(raw)
        val requests = List(array.length()) { index ->
            decodeRequest(array.getJSONObject(index), strict, prefs.getBoolean("watchCleanupPolicy", false))
        }
        val progress = readProgress(context, id)
        return Batch(requests, progress, prefs.getBoolean("deleteSources", false),
            prefs.getBoolean("cleanupAfterInstall", false), prefs.getBoolean("retry", false))
    }

    @Synchronized
    fun clear(context: Context, id: String) {
        if (currentId(context) != id) return
        // 清单仍存在时不能先删进度，否则进程重启会从第一项重新执行。
        if (!store(context).edit().clear().commit()) return
        cursor(context).edit().clear().apply()
        File(context.noBackupFilesDir, "zip_progress").listFiles()?.forEach {
            if (it.name.startsWith("$id-") && it.extension == "bin") it.delete()
        }
    }
}
