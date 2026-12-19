package com.rommel.translator.watch

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.rommel.translator.IntentExtras
import com.rommel.translator.MainActivity
import com.rommel.translator.R
import kotlinx.coroutines.flow.MutableStateFlow

/** 提醒只打开下载目录，不通过外部分享入口，也不创建解压任务。 */
internal object WatchReminder {
    private const val CHANNEL = "watch_downloads"
    val latest = MutableStateFlow("")

    fun clearChanged(context: Context, before: WatchConfig, next: WatchConfig) {
        val active = next.folders.mapTo(hashSetOf()) { it.token }
        for (folder in before.folders) {
            if (folder.rules.notifyOnly && (!next.enabled || folder.token !in active)) {
                latest.value = ""
                runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(folder.token, 1) }
            }
        }
    }

    fun post(context: Context, folder: WatchFolder, root: String, groups: List<WatchGroup>) {
        val title = "${folder.name} · 发现 ${groups.size} 个新压缩包"
        val detail = groups.take(3).joinToString("、") { it.name } + if (groups.size > 3) " 等" else ""
        latest.value = "$title · $detail"
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled() || Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val parent = groups.first().parentDocId?.takeIf { id -> groups.all { it.parentDocId == id } } ?: root
        val intent = Intent(context, MainActivity::class.java).apply {
            action = IntentExtras.ACTION_OPEN_RESULT
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(IntentExtras.EXTRA_RESULT_TREE, folder.uri)
            putExtra(IntentExtras.EXTRA_RESULT_DOC, parent)
            putExtra(IntentExtras.EXTRA_RESULT_TITLE, folder.name)
        }
        runCatching {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "下载提醒", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, folder.token.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notice = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_extract).setContentTitle(title).setContentText(detail)
                .setContentIntent(open).setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            manager.notify(folder.token, 1, notice)
        }
    }
}
