package com.rommel.translator

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 从“用其他应用打开 / 分享”进入应用的文件 */
data class IncomingFile(val uri: Uri, val name: String, val mime: String)

/** 一次从外部进入应用的文件集合（分享分卷压缩包时可能包含多个文件） */
data class IncomingBatch(val files: List<IncomingFile>) {
    val isMultiple: Boolean get() = files.size > 1
}

object IncomingFileBus {
    private val _incoming = MutableStateFlow<IncomingBatch?>(null)
    val incoming = _incoming.asStateFlow()

    fun post(files: List<IncomingFile>) {
        if (files.isNotEmpty()) _incoming.value = IncomingBatch(files)
    }

    fun clear() {
        _incoming.value = null
    }
}
