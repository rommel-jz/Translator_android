package com.rommel.translator.prefs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.rommel.translator.IntentExtras
import com.rommel.translator.MainActivity
import com.rommel.translator.R
import com.rommel.translator.archive.ExtractRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.util.UUID

/** 等待期间仅保存来源和原任务权限，输入值不写进待办或通知。 */
internal data class PendingPassword(
    val id: String, val request: ExtractRequest, val retry: Boolean,
    val deleteSources: Boolean, val cleanupAfterInstall: Boolean, val deferred: Boolean = false
) {
    init { require(request.password == null) }

    fun matches(other: ExtractRequest) = request.volumeUris == other.volumeUris &&
        request.selected == other.selected && request.outputTreeUri == other.outputTreeUri &&
        request.outputParentDocId == other.outputParentDocId
}

/** 解压队列会被下一批下载替换，待输入密码的任务独立保存。 */
internal object PasswordRequests {
    private const val CHANNEL = "archive_password"
    private const val ID = 1004
    private val queue = MutableStateFlow<List<PendingPassword>>(emptyList())
    private var loaded = false
    private fun store(context: Context) = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)

    @Synchronized
    fun pending(context: Context) = queue.asStateFlow().also {
        if (!loaded) {
            val entries = runCatching { JSONArray(store(context).getString("items", "[]")) }.getOrDefault(JSONArray())
            queue.value = (0 until entries.length()).mapNotNull { index ->
                runCatching {
                    val item = entries.getJSONObject(index)
                    PendingPassword(item.getString("id"), PendingExtractStore.decodeRequest(item),
                        item.getBoolean("retry"), item.getBoolean("deleteSources"),
                        item.getBoolean("cleanupAfterInstall"), item.optBoolean("deferred"))
                }.getOrNull()
            }
            loaded = true
        }
    }

    @Synchronized
    fun add(context: Context, request: ExtractRequest, batch: PendingExtractStore.Batch): Boolean {
        val item = PendingPassword(UUID.randomUUID().toString(), request.copy(password = null),
            !request.password.isNullOrEmpty(), batch.deleteSources, batch.cleanupAfterInstall)
        val remaining = pending(context).value.filterNot { it.matches(request) }
        return save(context, if (item.retry) listOf(item) + remaining else remaining + item)
    }

    @Synchronized
    fun remove(context: Context, id: String) = save(context, pending(context).value.filterNot { it.id == id })

    @Synchronized
    fun completed(context: Context, request: ExtractRequest) {
        val items = pending(context).value
        if (items.any { it.matches(request) }) save(context, items.filterNot { it.matches(request) })
    }

    @Synchronized
    fun later(context: Context, id: String) =
        save(context, pending(context).value.map { if (it.id == id) it.copy(deferred = true) else it })

    @Synchronized
    fun show(context: Context) = save(context, pending(context).value.map { it.copy(deferred = false) })

    private fun save(context: Context, items: List<PendingPassword>): Boolean {
        if (items == queue.value) return true
        val saved = runCatching {
            val array = JSONArray()
            for (item in items) array.put(PendingExtractStore.encodeRequest(item.request)
                .put("id", item.id).put("retry", item.retry).put("deferred", item.deferred)
                .put("deleteSources", item.deleteSources).put("cleanupAfterInstall", item.cleanupAfterInstall))
            store(context).edit().putString("items", array.toString()).commit()
        }.getOrDefault(false)
        if (!saved) return false
        queue.value = items
        runCatching { notifyPending(context, items) }
        return true
    }

    private fun notifyPending(context: Context, items: List<PendingPassword>) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (items.isEmpty()) return manager.cancel(ID)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "解压密码", NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(context, MainActivity::class.java).setAction(IntentExtras.ACTION_PASSWORD)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE)
        val title = if (items.size == 1) "需要解压密码" else "${items.size} 个压缩包需要密码"
        manager.notify(ID, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_extract).setContentTitle(title)
            .setContentText("点此输入密码 · ${items.first().request.archiveName.take(100)}")
            .setOnlyAlertOnce(true).setContentIntent(action).build())
    }
}
