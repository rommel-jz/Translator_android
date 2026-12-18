package com.rommel.translator.prefs

import android.content.Context
import android.net.Uri
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ExtractRequest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 持久化解压任务：
 * - 开始解压时保存
 * - 正常完成/取消/失败时清除
 * - 如果应用被系统杀掉，重新打开应用时可以自动继续
 */
object PendingExtractStore {

    private const val PREFS = "extract_pending"
    private const val KEY = "pending"

    fun save(context: Context, request: ExtractRequest) {
        val obj = JSONObject().apply {
            put("archiveName", request.archiveName)
            put("format", request.format.name)
            val volumes = JSONArray()
            request.volumeUris.forEach { volumes.put(it.toString()) }
            put("volumes", volumes)
            if (request.password != null) put("password", request.password)
            put("outputTreeUri", request.outputTreeUri.toString())
            put("outputFolderName", request.outputFolderName)
            if (request.outputParentDocId != null) put("outputParentDocId", request.outputParentDocId)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, obj.toString())
            .apply()
    }

    fun load(context: Context): ExtractRequest? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val arr = obj.getJSONArray("volumes")
            val volumes = (0 until arr.length()).mapNotNull { i ->
                arr.optString(i, "").takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            }
            if (volumes.isEmpty()) return null
            ExtractRequest(
                archiveName = obj.getString("archiveName"),
                format = runCatching {
                    ArchiveFormat.valueOf(obj.getString("format"))
                }.getOrDefault(ArchiveFormat.UNKNOWN),
                volumeUris = volumes,
                password = if (obj.has("password") && !obj.isNull("password")) {
                    obj.getString("password").takeIf { it.isNotEmpty() }
                } else {
                    null
                },
                outputTreeUri = Uri.parse(obj.getString("outputTreeUri")),
                outputFolderName = obj.getString("outputFolderName"),
                outputParentDocId = if (obj.has("outputParentDocId") && !obj.isNull("outputParentDocId")) {
                    obj.getString("outputParentDocId").takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            )
        }.getOrNull()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY)
            .apply()
    }
}
