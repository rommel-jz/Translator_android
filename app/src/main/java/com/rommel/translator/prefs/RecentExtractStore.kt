package com.rommel.translator.prefs

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject

/** 最近一次解压结果记录 */
data class RecentExtract(
    val archiveName: String,
    val outputTitle: String,
    val outputTreeUri: String,
    val outputDocId: String,
    val timestamp: Long
)

object RecentExtractStore {
    private const val PREFS = "extract_prefs"
    private const val KEY = "recent_extracts"
    private const val MAX = 10

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(context: Context): List<RecentExtract> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val tree = o.optString("tree", "")
                val docId = o.optString("docId", "")
                if (tree.isBlank() || docId.isBlank()) return@mapNotNull null
                RecentExtract(
                    archiveName = o.optString("archive", ""),
                    outputTitle = o.optString("title", "解压结果"),
                    outputTreeUri = tree,
                    outputDocId = docId,
                    timestamp = o.optLong("time", 0L)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, entry: RecentExtract) {
        val current = list(context).filterNot {
            it.outputTreeUri == entry.outputTreeUri && it.outputDocId == entry.outputDocId
        }
        save(context, (listOf(entry) + current).take(MAX))
    }

    fun removeOutput(context: Context, uri: Uri) {
        val docId = DocumentsContract.getDocumentId(uri)
        save(context, list(context).filterNot {
            it.outputDocId == docId && Uri.parse(it.outputTreeUri).authority == uri.authority
        })
    }

    private fun save(context: Context, items: List<RecentExtract>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("archive", it.archiveName)
                    .put("title", it.outputTitle)
                    .put("tree", it.outputTreeUri)
                    .put("docId", it.outputDocId)
                    .put("time", it.timestamp)
            )
        }
        prefs(context).edit().putString(KEY, arr.toString()).apply()
    }

    fun latest(context: Context): RecentExtract? = list(context).firstOrNull()
}
