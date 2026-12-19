package com.rommel.translator.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class UpdateResponse(
    val length: Long, val input: InputStream, private val disconnect: () -> Unit = {}
) : Closeable {
    override fun close() {
        try { input.close() } finally { disconnect() }
    }
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private suspend fun checkDownload(file: File, info: UpdateInfo, verify: (File) -> Unit): String {
    val job = currentCoroutineContext()
    job.ensureActive()
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        input.mark(2)
        check(input.read() == 'P'.code && input.read() == 'K'.code) { "下载的文件不是有效的 APK" }
        input.reset()
        val buffer = ByteArray(128 * 1024)
        while (true) {
            job.ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    val hash = digest.digest().hex()
    check(info.apkSha256 == null || hash.equals(info.apkSha256, ignoreCase = true)) {
        "安装包校验失败，请重新下载"
    }
    verify(file)
    job.ensureActive()
    return hash
}

/** 只有完整读回、核对过清单与版本的候选包才可以进入安装流程。 */
internal class VerifiedUpdate(val file: File, val versionCode: Long, private val sha256: String) {
    suspend fun checkFile(info: UpdateInfo, verify: (File) -> Unit): File {
        check(versionCode == info.versionCode && file.isFile &&
            checkDownload(file, info, verify) == sha256) { "更新包已变化，请重新下载" }
        return file
    }
}

/** 每次请求使用独立的候选文件。取消、断流或核验失败时只清理本次文件。 */
internal suspend fun downloadUpdate(
    dir: File, info: UpdateInfo, urls: List<String>, open: (String) -> UpdateResponse,
    verify: (File) -> Unit, progress: suspend (Int, Long) -> Unit = { _, _ -> }
): VerifiedUpdate {
    val job = currentCoroutineContext()
    check(dir.mkdirs() || dir.isDirectory) { "无法创建更新缓存" }
    val buffer = ByteArray(64 * 1024)
    var lastError: Exception? = null
    var invalid: Exception? = null
    for (url in urls) {
        job.ensureActive()
        progress(-1, 0L)
        val candidate = File.createTempFile("candidate-", ".apk", dir)
        try {
            open(url).use { response ->
                val total = response.length
                var done = 0L
                var lastReport = 0L
                var percent = -1
                candidate.outputStream().buffered(128 * 1024).use { out ->
                    while (true) {
                        job.ensureActive()
                        val n = response.input.read(buffer)
                        if (n < 0) break
                        done += n
                        check(total <= 0 || done <= total) { "下载内容超过预期大小" }
                        out.write(buffer, 0, n)
                        val current = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 99) else -1
                        if (current != percent || done - lastReport >= 512 * 1024) {
                            progress(current, done)
                            lastReport = done
                            percent = current
                        }
                    }
                }
                check(done > 0 && (total <= 0 || total == done) && candidate.length() == done) {
                    "更新包下载不完整"
                }
            }
            val digest = try {
                checkDownload(candidate, info, verify)
            } catch (e: Exception) {
                invalid = e
                throw e
            }
            progress(100, candidate.length())
            job.ensureActive()
            val target = File(dir, "update-${info.versionCode}-$digest.apk")
            Files.move(candidate.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            return VerifiedUpdate(target, info.versionCode, digest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            job.ensureActive()
            lastError = e
        } finally {
            candidate.delete()
        }
    }
    throw invalid ?: lastError ?: IllegalStateException("没有可用的下载地址")
}
