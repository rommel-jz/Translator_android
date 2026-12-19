package com.rommel.translator.ui

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.security.MessageDigest

private val sha256Text = Regex("""(?:sha256:)?([a-fA-F0-9]{64})""", RegexOption.IGNORE_CASE)

internal fun parseSha256(value: String): String? =
    sha256Text.matchEntire(value.trim())?.groupValues?.get(1)?.lowercase()

/** 只读取用户选定的文档，读前和读后都核对文档信息。 */
internal suspend fun fileSha256(
    item: FileEntry,
    current: () -> FileEntry?,
    open: () -> InputStream?,
    progress: (Long) -> Unit = {}
): String {
    val job = currentCoroutineContext()
    job.ensureActive()
    check(!item.isDir) { "请选择单个文件" }
    val before = item.requireCurrent(current())
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var bytes = 0L
    job.ensureActive()
    (open() ?: error("无法读取文件")).use { input ->
        while (true) {
            job.ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            check(n > 0) { "文件读取中断" }
            digest.update(buffer, 0, n)
            bytes += n
            check(before.size < 0 || bytes <= before.size) { "计算期间文件大小发生变化" }
            progress(bytes)
        }
    }
    job.ensureActive()
    check(before.size < 0 || bytes == before.size) { "文件未读取完整" }
    check(before == current()) { "文件已变化或无法核对，请刷新后重试" }
    job.ensureActive()
    return digest.digest().joinToString("") { "%02x".format(it) }
}
