package com.rommel.translator

import android.net.Uri
import com.rommel.translator.storage.validDocumentName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 从“用其他应用打开 / 分享”进入应用的文件 */
data class IncomingFile(val uri: Uri, val name: String, val mime: String)

/** 文档 URI 的最后一段解码后可能是完整路径，例如 primary:Download/a.zip。 */
internal fun incomingFileName(displayName: String?, lastSegment: String?): String =
    displayName?.takeIf { it.isNotBlank() }
        ?: lastSegment?.substringAfterLast('/')?.substringAfterLast('\\')?.substringAfterLast(':')
            ?.takeIf(::validDocumentName) ?: "共享文件"

/** 每次分享都创建独立实例，避免 StateFlow 合并内容相同的两批文件。 */
class IncomingBatch(val files: List<IncomingFile>) {
    val isMultiple: Boolean get() = files.size > 1
}

object IncomingFileBus {
    private val _incoming = MutableStateFlow<IncomingBatch?>(null)
    val incoming = _incoming.asStateFlow()

    fun post(batch: IncomingBatch) {
        _incoming.value = batch
    }

    /** 保存或提交解压期间可能再次收到分享，只更新本次操作对应的批次。 */
    fun finish(batch: IncomingBatch, remaining: List<IncomingFile> = emptyList()) {
        _incoming.compareAndSet(batch, if (remaining.isEmpty()) null else IncomingBatch(remaining))
    }
}
