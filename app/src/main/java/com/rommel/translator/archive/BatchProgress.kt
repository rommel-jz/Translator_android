package com.rommel.translator.archive

/** 只保留少量错误详情，长队列的状态和通知不会随文件数无限增长。 */
internal data class BatchProgress(
    val completed: Int = 0,
    val failed: Int = 0,
    val partial: Int = 0,
    val details: List<String> = emptyList()
) {
    val succeeded get() = completed - failed - partial

    fun advance(name: String, error: String?, partial: Boolean = false): BatchProgress {
        val problem = error ?: if (partial) "有内容未能展开或核对，已保留原包" else null
        return copy(
            completed = completed + 1,
            failed = failed + if (error != null) 1 else 0,
            partial = this.partial + if (partial && error == null) 1 else 0,
            details = if (problem == null || details.size >= 3) details
                else details + "${name.take(72)} · ${problem.take(120)}"
        )
    }

    fun summary(total: Int) = buildString {
        append("成功 $succeeded")
        if (partial > 0) append(" · 部分完成 $partial")
        if (failed > 0) append(" · 失败 $failed")
        if (completed < total) append(" · 未处理 ${total - completed}")
        details.forEach { append('\n').append(it) }
    }

    fun shouldOfferInstall(enabled: Boolean, apkCount: Int) =
        enabled && completed > 0 && failed == 0 && partial == 0 && apkCount == 1
}
