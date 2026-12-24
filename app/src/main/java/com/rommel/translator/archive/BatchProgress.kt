package com.rommel.translator.archive

/** 只保留少量错误详情，长队列的状态和通知不会随文件数无限增长。 */
internal data class BatchProgress(
    val completed: Int = 0,
    val failed: Int = 0,
    val partial: Int = 0,
    val details: List<String> = emptyList(),
    // K 已移交密码待办，W 等待下载。只有 F/P 进入普通失败重试。
    val retryState: String = ""
) {
    val cancelled get() = retryState.count { it == 'C' }
    private val waiting get() = retryState.take(completed).count { it == 'W' }
    val passwordCount get() = retryState.take(completed).count { it == 'K' }
    val succeeded get() = completed - failed - partial - cancelled - waiting - passwordCount

    fun waitForPassword() = copy(completed = completed + 1, retryState = retryState.padEnd(completed, '-') + 'K')

    fun skip() = copy(completed = completed + 1, retryState = retryState.padEnd(completed, '-') + 'C')

    fun waitForDownload() = copy(completed = completed + 1, retryState = retryState.padEnd(completed, '-') + 'W')

    fun waitingAt(index: Int) = index in 0 until completed && retryState.getOrNull(index) == 'W'

    /** 提交取消和任务完成可能交错。只推进仍指向该请求的游标，落盘成功后才通知解码器。 */
    fun cancelCurrent(index: Int, persist: (BatchProgress) -> Boolean): Boolean =
        completed == index && persist(skip())

    fun advance(name: String, error: String?, partial: Boolean = false): BatchProgress {
        val problem = error ?: if (partial) "有内容未能展开或核对，已保留原包" else null
        return copy(
            completed = completed + 1,
            failed = failed + if (error != null) 1 else 0,
            partial = this.partial + if (partial && error == null) 1 else 0,
            retryState = if (error == null) retryState else retryState.padEnd(completed, '-') +
                if (error.contains("密码") || error.contains("password", ignoreCase = true)) 'P' else 'F',
            details = if (problem == null || details.size >= 3) details
                else details + "${name.take(72)} · ${problem.take(120)}"
        )
    }

    fun <T : Any> retryItems(item: (Int, Boolean) -> T): List<T> =
        retryState.mapIndexedNotNull { index, code ->
            if (index < completed && (code == 'P' || code == 'F')) item(index, code == 'P') else null
        }

    fun summary(total: Int) = buildString {
        append("成功 $succeeded")
        if (partial > 0) append(" · 部分完成 $partial")
        if (waiting > 0) append(" · 等待下载 $waiting")
        if (passwordCount > 0) append(" · 待输入密码 $passwordCount")
        if (cancelled > 0) append(" · 已取消 $cancelled")
        if (failed > 0) append(" · 失败 $failed")
        if (completed < total) append(" · 未处理 ${total - completed}")
        details.forEach { append('\n').append(it) }
    }

    fun shouldOfferInstall(enabled: Boolean, apkCount: Int) =
        enabled && completed > 0 && succeeded == completed && apkCount == 1
}

internal fun pastedPassword(text: String?): String? =
    text?.trimEnd('\r', '\n')?.takeIf { it.isNotEmpty() && '\r' !in it && '\n' !in it }
