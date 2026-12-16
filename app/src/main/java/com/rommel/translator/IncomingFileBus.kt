package com.rommel.translator

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 从“用其他应用打开 / 分享”进入应用的文件 */
data class IncomingFile(val uri: Uri, val name: String, val mime: String)

object IncomingFileBus {
    private val _incoming = MutableStateFlow<IncomingFile?>(null)
    val incoming = _incoming.asStateFlow()

    fun post(file: IncomingFile) {
        _incoming.value = file
    }

    fun clear() {
        _incoming.value = null
    }
}
