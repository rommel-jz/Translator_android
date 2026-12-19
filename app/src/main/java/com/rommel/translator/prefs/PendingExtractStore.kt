package com.rommel.translator.prefs

import android.content.Context
import android.net.Uri
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.BatchProgress
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.SourceCleanup
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Intent 仅携带任务 ID。清单只写一次，进度单独存放，避免批量解压时反复序列化全部 URI。 */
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

    fun save(context: Context, requests: List<ExtractRequest>, retry: Boolean = false): String {
        val id = UUID.randomUUID().toString()
        val array = JSONArray()
        requests.forEach { request ->
            array.put(JSONObject().apply {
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
                put("manualVolumeKey", request.manualVolumeKey)
            })
        }
        store(context).edit().putString("pending", array.toString()).putString("id", id)
            .putBoolean("watched", requests.any { it.watchToken != null })
            .putBoolean("retry", retry)
            .putBoolean("deleteSources", SourceCleanup.enabled(context))
            .putBoolean("cleanupAfterInstall", InstallCleanup.enabled(context))
            .apply()
        return id
    }

    fun checkpoint(context: Context, id: String, progress: BatchProgress) {
        cursor(context).edit().putString("id", id).putInt("completed", progress.completed)
            .putInt("failed", progress.failed).putInt("partial", progress.partial)
            .putString("retryState", progress.retryState)
            .putString("details", JSONArray(progress.details).toString()).commit()
    }

    fun load(context: Context, id: String): Batch? {
        if (currentId(context) != id) return null
        val raw = store(context).getString("pending", null) ?: return null
        val array = if (id == LEGACY) JSONArray().put(JSONObject(raw)) else JSONArray(raw)
        val requests = (0 until array.length()).map { index ->
            val obj = array.getJSONObject(index)
            val volumes = obj.getJSONArray("volumes")
            require(volumes.length() > 0)
            ExtractRequest(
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
                manualVolumeKey = obj.optString("manualVolumeKey").takeIf { it.isNotEmpty() }
            )
        }
        val saved = cursor(context)
        val progress = if (saved.getString("id", null) == id) {
            val details = JSONArray(saved.getString("details", "[]"))
            BatchProgress(
                saved.getInt("completed", 0), saved.getInt("failed", 0), saved.getInt("partial", 0),
                (0 until details.length()).map { details.getString(it) },
                saved.getString("retryState", "").orEmpty()
            )
        } else BatchProgress()
        val prefs = store(context)
        return Batch(requests, progress, prefs.getBoolean("deleteSources", false),
            prefs.getBoolean("cleanupAfterInstall", false), prefs.getBoolean("retry", false))
    }

    fun clear(context: Context, id: String) {
        if (currentId(context) != id) return
        store(context).edit().clear().apply()
        cursor(context).edit().clear().apply()
    }
}
