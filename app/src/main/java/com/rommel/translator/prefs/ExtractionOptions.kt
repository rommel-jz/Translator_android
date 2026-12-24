package com.rommel.translator.prefs

import android.content.Context
import com.rommel.translator.watch.WatchInstallOffer

/** 自动操作仅在用户主动开启后生效。 */
internal object ExtractionOptions {
    const val NESTED = "expand_inner_archives"
    const val INSTALL = "offer_single_apk"
    const val INCOMING = "auto_extract_incoming"

    fun enabled(context: Context, key: String) =
        context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE).getBoolean(key, false)

    fun set(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE).edit().putBoolean(key, value).apply()
        if (key == INSTALL) WatchInstallOffer.refresh(context)
    }
}
