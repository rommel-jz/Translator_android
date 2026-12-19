package com.rommel.translator.prefs

import android.content.Context
import com.rommel.translator.archive.VolumeResolver
import org.json.JSONArray
import org.json.JSONObject

/** 密码本中的一条记录：某个压缩包对应的密码 */
data class SavedPassword(val archiveKey: String, val password: String)

private const val MAX_COMMON = 30

/** 常用列表只记录仍有压缩包引用的密码，保留原来的使用顺序。 */
internal class VaultContents(val passwords: Map<String, String>, history: List<String>) {
    val common = history.filter { it in passwords.values }.distinct().take(MAX_COMMON)

    fun without(key: String) = VaultContents(passwords - key, common)

    fun withSaved(key: String, password: String) =
        VaultContents(passwords + (key to password), listOf(password) + common)
}

/**
 * 记住解压成功的密码（按压缩包基础名），以及常用密码列表。
 * 下次选择同名/同系列压缩包时自动填入，并在自动尝试密码时优先使用常用密码。
 */
object PasswordVault {
    private const val PREFS = "extract_prefs"
    private const val KEY_MAP = "password_map"
    private const val KEY_COMMON = "password_common"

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

    private fun read(context: Context): VaultContents {
        val prefs = prefs(context)
        val passwords = try {
            val obj = JSONObject(prefs.getString(KEY_MAP, null) ?: "{}")
            obj.keys().asSequence().mapNotNull { key ->
                val password = obj.optString(key, "")
                if (key.isBlank() || password.isEmpty()) null else key to password
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val history = try {
            val arr = JSONArray(prefs.getString(KEY_COMMON, null) ?: "[]")
            (0 until arr.length()).map { arr.optString(it, "") }
        } catch (_: Exception) {
            emptyList()
        }
        val book = VaultContents(passwords, history)
        // 旧版单条删除只更新了映射。首次读取时同步清掉已失去引用的记录。
        if (book.common != history) {
            prefs.edit().putString(KEY_COMMON, JSONArray(book.common).toString()).apply()
        }
        return book
    }

    private fun write(context: Context, book: VaultContents) {
        prefs(context).edit()
            .putString(KEY_MAP, JSONObject(book.passwords).toString())
            .putString(KEY_COMMON, JSONArray(book.common).toString())
            .apply()
    }

    @Synchronized
    fun commonPasswords(context: Context): List<String> = read(context).common

    @Synchronized
    fun save(context: Context, archiveName: String, password: String?) {
        if (password.isNullOrBlank()) return
        val key = keyOf(archiveName)
        if (key.isBlank()) return
        write(context, read(context).withSaved(key, password))
    }

    @Synchronized
    fun entries(context: Context): List<SavedPassword> =
        read(context).passwords.map { (key, password) -> SavedPassword(key, password) }

    @Synchronized
    fun remove(context: Context, archiveKey: String) {
        write(context, read(context).without(archiveKey))
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_MAP)
            .remove(KEY_COMMON)
            .apply()
    }
}
