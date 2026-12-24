package com.rommel.translator.watch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.rommel.translator.MainActivity
import com.rommel.translator.R
import com.rommel.translator.archive.ExtractedApk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 通知只负责打开应用。队列独立于解压进度，文件地址只能来自本应用发布并核对过的结果。 */
internal object WatchInstallOffer {
    private const val CHANNEL = "watch_install"
    private const val ID = 1003
    private val queue = MutableStateFlow(WatchInstallQueue())
    private var loaded = false
    private fun store(context: Context) = context.getSharedPreferences("watch_offer", Context.MODE_PRIVATE)

    private fun encode(item: PendingWatchInstall) = with(item.apk) {
        JSONObject().put("token", item.token).put("archive", item.archive)
            .put("uri", uri).put("name", name).put("size", size).put("modified", modified)
            .put("folder", folder).put("root", rootUri).put("keepReason", keepReason)
    }

    private fun decode(obj: JSONObject) = runCatching {
        PendingWatchInstall(obj.getString("archive"), obj.getString("token"), ExtractedApk(
            obj.getString("uri"), obj.getString("name"), obj.getLong("size"), obj.getLong("modified"),
            obj.getString("folder"), obj.getString("root"), obj.optString("keepReason", "").let {
                if (it.startsWith("此监听目录未允许清理")) "旧版解压时未登记清理，安装后保留文件" else it
            }
        ))
    }.getOrNull()

    @Synchronized
    fun pending(context: Context): StateFlow<WatchInstallQueue> {
        if (!loaded) {
            val prefs = store(context)
            val saved = runCatching {
                if (prefs.contains("id")) listOfNotNull(decode(JSONObject(prefs.all)))
                else {
                    val array = JSONArray(prefs.getString("queue", "[]"))
                    (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::decode) }
                }
            }.getOrDefault(emptyList())
            loaded = true
            if (saved.isNotEmpty() || prefs.contains("id")) {
                publish(context, WatchInstallQueue(saved).allowed { WatchControl.allowInstall(context, it) })
            }
        }
        return queue
    }

    @Synchronized
    fun refresh(context: Context) {
        val current = pending(context).value
        val next = current.allowed { WatchControl.allowInstall(context, it) }
        if (next != current) publish(context, next)
    }

    @Synchronized
    fun add(context: Context, offer: PendingWatchInstall): Boolean {
        if (!WatchControl.allowInstall(context, offer.token)) return false
        val current = pending(context).value
        val next = current.append(offer)
        if (next != current) publish(context, next)
        return true
    }

    /** 核对文件期间可能追加了新任务、撤销了规则或已在别处安装。只能消费原来的队首。 */
    @Synchronized
    fun consume(context: Context, expected: PendingWatchInstall): Boolean {
        val current = pending(context).value
        val next = current.consume(expected)
        if (current === next) return false
        publish(context, next)
        return WatchControl.allowInstall(context, expected.token)
    }

    private fun publish(context: Context, next: WatchInstallQueue) {
        val array = JSONArray()
        next.items.forEach { array.put(encode(it)) }
        store(context).edit().clear().putString("queue", array.toString()).apply()
        queue.value = next
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val first = next.head ?: return manager.cancel(ID)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "待安装应用", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val notice = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_extract)
                .setContentTitle("${next.items.size} 个应用待安装 · 点此打开安装确认")
                .setContentText("${first.archive} · ${first.apk.name}")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .addAction(android.R.drawable.ic_menu_view, "确认安装", open)
                .setOnlyAlertOnce(true).setContentIntent(open).build()
            manager.notify(ID, notice)
        }
    }
}
