package com.rommel.translator.prefs

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 收藏的文件夹 */
data class FolderBookmark(val uri: String, val name: String)

/** 上次使用文件夹、默认文件夹、收藏文件夹的本地存储 */
object FolderPrefs {

    private const val PREFS = "extract_prefs"
    private const val KEY_LAST = "last_tree_uri"
    private const val KEY_DEFAULT = "default_tree_uri"
    private const val KEY_DEFAULT_NAME = "default_tree_name"
    private const val KEY_BOOKMARKS = "folder_bookmarks"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastFolder(context: Context): String? = prefs(context).getString(KEY_LAST, null)

    fun setLastFolder(context: Context, uri: String) {
        prefs(context).edit().putString(KEY_LAST, uri).apply()
    }

    fun defaultFolder(context: Context): String? = prefs(context).getString(KEY_DEFAULT, null)

    fun defaultFolderName(context: Context): String =
        prefs(context).getString(KEY_DEFAULT_NAME, "") ?: ""

    fun setDefaultFolder(context: Context, uri: String, name: String) {
        prefs(context).edit()
            .putString(KEY_DEFAULT, uri)
            .putString(KEY_DEFAULT_NAME, name)
            .apply()
    }

    fun bookmarks(context: Context): List<FolderBookmark> {
        val raw = prefs(context).getString(KEY_BOOKMARKS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val uri = obj.optString("uri", "")
                if (uri.isBlank()) return@mapNotNull null
                FolderBookmark(uri, obj.optString("name", uri))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addBookmark(context: Context, uri: String, name: String) {
        val current = bookmarks(context).filterNot { it.uri == uri } + FolderBookmark(uri, name)
        saveBookmarks(context, current)
    }

    fun removeBookmark(context: Context, uri: String) {
        saveBookmarks(context, bookmarks(context).filterNot { it.uri == uri })
    }

    fun isBookmarked(context: Context, uri: String): Boolean =
        bookmarks(context).any { it.uri == uri }

    private fun saveBookmarks(context: Context, items: List<FolderBookmark>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject().put("uri", it.uri).put("name", it.name))
        }
        prefs(context).edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }
}
