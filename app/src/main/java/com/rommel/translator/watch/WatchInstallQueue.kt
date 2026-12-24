package com.rommel.translator.watch

import com.rommel.translator.archive.ExtractedApk

internal data class PendingWatchInstall(val archive: String, val token: String, val apk: ExtractedApk) {
    companion object {
        fun from(
            archive: String, token: String?, enabled: Boolean, complete: Boolean,
            count: Int, apks: List<ExtractedApk>
        ): PendingWatchInstall? {
            if (!enabled || token == null || !complete || count != 1) return null
            val apk = apks.singleOrNull() ?: return null
            if (apk.modified <= 0 || apk.size <= 0) return null
            return PendingWatchInstall(archive, token, apk)
        }
    }
}

internal data class WatchInstallQueue(val items: List<PendingWatchInstall> = emptyList()) {
    val head get() = items.firstOrNull()

    fun append(offer: PendingWatchInstall): WatchInstallQueue {
        if (offer in items) return this
        return WatchInstallQueue(items.filterNot { it.apk.uri == offer.apk.uri } + offer)
    }

    fun allowed(accept: (String) -> Boolean) = WatchInstallQueue(items.filter { accept(it.token) })

    fun consume(expected: PendingWatchInstall) =
        if (head == expected) WatchInstallQueue(items.drop(1)) else this
}

internal fun installKeepReason(
    complete: Boolean, allowed: Boolean, sourceKnown: Boolean, enabled: Boolean, registered: Boolean
): String = when {
    !complete -> "本次未完整解压，安装后保留文件"
    !allowed -> "此监听目录已设为保留文件，可在「下载后自动解压」的目录规则中修改"
    !sourceKnown -> "原包信息不完整，安装后保留文件"
    !enabled -> "解压时未开启安装后清理，已保留文件"
    !registered -> "未能登记清理清单，安装后保留文件"
    else -> ""
}
