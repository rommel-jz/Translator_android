package com.rommel.translator.watch

import android.content.Context
import android.net.Uri
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ExtractState
import com.rommel.translator.archive.ExtractedApk

/** 后台解压结束后进程可能被回收。通知只携带随机队列 ID，安装文档始终取自本应用的记录。 */
internal object WatchInstallOffer {
    const val EXTRA = "watch_offer"
    private fun store(context: Context) = context.getSharedPreferences("watch_offer", Context.MODE_PRIVATE)

    fun save(context: Context, id: String, state: ExtractState) {
        val token = state.watchToken ?: return
        if (!WatchControl.allowInstall(context, token)) return
        val apk = state.apks.single()
        store(context).edit().clear()
            .putString("id", id).putString("token", token).putString("uri", apk.uri).putString("name", apk.name)
            .putLong("size", apk.size).putLong("modified", apk.modified)
            .putString("root", apk.rootUri).putString("folder", apk.folder)
            .putString("tree", state.outputTreeUri?.toString())
            .putString("archive", state.archiveName).putString("stage", state.stage)
            .apply()
    }

    fun clear(context: Context) {
        val prefs = store(context)
        if (prefs.contains("id")) prefs.edit().clear().apply()
    }

    fun restore(context: Context, id: String) {
        val prefs = store(context)
        val token = prefs.getString("token", null) ?: return
        if (prefs.getString("id", null) != id || !WatchControl.allowInstall(context, token)) return
        val apk = ExtractedApk(
            prefs.getString("uri", null) ?: return, prefs.getString("name", null) ?: return,
            prefs.getLong("size", 0), prefs.getLong("modified", 0),
            prefs.getString("folder", null) ?: return, prefs.getString("root", null) ?: return
        )
        val tree = prefs.getString("tree", null) ?: return
        // 已有进程内任务时不覆盖。OfferInstallation 会在前台再核对 APK 元数据并消费一次。
        ExtractStatus.update { current ->
            if (current != ExtractState()) current else ExtractState(
                done = true, percent = 100, stage = prefs.getString("stage", null) ?: "解压完成",
                archiveName = prefs.getString("archive", null).orEmpty(),
                outputUri = Uri.parse(apk.rootUri), outputTreeUri = Uri.parse(tree),
                outputFolderName = apk.folder, apks = listOf(apk), apkCount = 1, autoInstallPending = true,
                watchToken = token
            )
        }
    }
}
