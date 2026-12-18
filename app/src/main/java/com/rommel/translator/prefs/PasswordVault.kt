package com.rommel.translator.prefs

import android.content.Context
import com.rommel.translator.archive.VolumeResolver
import org.json.JSONArray
import org.json.JSONObject

/** 密码本中的一条记录：某个压缩包对应的密码 */
data class SavedPassword(val archiveKey: String, val password: String)

/**
 * 记住解压成功的密码（按压缩包基础名），以及常用密码列表。
 * 下次选择同名/同系列压缩包时自动填入，并在自动尝试密码时优先使用常用密码。
 */
object PasswordVault {
    private const val PREFS = "extract_prefs"
    private const val KEY_MAP = "password_map"
    private const val KEY_COMMON = "password_common"
    private const val MAX_COMMON = 30

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyOf(archiveName: String): String =
        VolumeResolver.baseName(archiveName)
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase()

    fun passwordFor(context: Context, archiveName: String): String? {
        val key = keyOf(archiveName)
        if (key.isBlank()) return null
        val raw = prefs(context).getString(KEY_MAP, null) ?: return null
        return try {
            JSONObject(raw).optString(key, "").takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun commonPasswords(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_COMMON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i, "").takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, archiveName: String, password: String?) {
        if (password.isNullOrBlank()) return
        val key = keyOf(archiveName)
        if (key.isBlank()) return
        val map = try {
            JSONObject(prefs(context).getString(KEY_MAP, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        map.put(key, password)
        val common = (listOf(password) + commonPasswords(context).filter { it != password })
            .take(MAX_COMMON)
        val arr = JSONArray()
        common.forEach { arr.put(it) }
        prefs(context).edit()
            .putString(KEY_MAP, map.toString())
            .putString(KEY_COMMON, arr.toString())
            .apply()
    }

    fun entries(context: Context): List<SavedPassword> {
        val raw = prefs(context).getString(KEY_MAP, null) ?: return emptyList()
        return try {
            val obj = JSONObject(raw)
            obj.keys().asSequence().mapNotNull { k ->
                val pw = obj.optString(k, "")
                if (k.isBlank() || pw.isEmpty()) null else SavedPassword(k, pw)
            }.toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun remove(context: Context, archiveKey: String) {
        val raw = prefs(context).getString(KEY_MAP, null) ?: return
        try {
            val obj = JSONObject(raw)
            obj.remove(archiveKey)
            prefs(context).edit().putString(KEY_MAP, obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_MAP)
            .remove(KEY_COMMON)
            .apply()
    }
}
