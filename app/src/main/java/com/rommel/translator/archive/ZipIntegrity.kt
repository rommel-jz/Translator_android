package com.rommel.translator.archive

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException

/** 只读检测。复用普通 ZIP 解码器的文件头、压缩长度、输出长度和 CRC 校验。 */
internal object ZipIntegrity {
    /** 区分已发现的校验问题和不支持、授权失效等无法检测的情形。 */
    class CheckFailed(message: String, cause: Throwable? = null) : IOException(message, cause)

    class Result internal constructor(
        val fileCount: Int, val bytes: Long, private val identity: DirectZip.Identity
    ) {
        fun matches(current: FileChannel, checkActive: () -> Unit): Boolean =
            identity.matches(current, checkActive)
    }

    // 不缓存解码内容，也不让 OutputStream 的默认实现逐字节调用 write。
    private val discard = object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    /** 调用方持有并关闭通道。进度按解码后的字节累计，空文件也会报告文件名。 */
    fun check(
        channel: FileChannel, checkActive: () -> Unit,
        progress: (name: String, done: Long, total: Long) -> Unit
    ): Result {
        val zip = try {
            DirectZip.open(channel, checkActive)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw CheckFailed(e.message ?: "ZIP 目录不完整或无法读取", e)
        } ?: throw unsupportedOrIncomplete(channel)
        var files = 0
        var done = 0L
        for (item in zip.entries) {
            checkActive()
            if (item.directory) continue
            progress(item.path, done, zip.totalSize)
            try {
                zip.write(item, discard) { count ->
                    checkActive()
                    progress(item.path, done + count, zip.totalSize)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message?.removeSuffix("：${item.path}")?.takeIf { it.isNotBlank() } ?: "解码异常"
                val detail = if ("失败" in reason || "异常" in reason) reason else "解码失败。$reason"
                throw CheckFailed("${item.path}\n$detail", e)
            }
            done += item.size
            files++
        }
        checkActive()
        if (!zip.unchanged(channel, checkActive)) throw IOException("检测期间 ZIP 文件发生变化，请重新检测")
        return Result(files, done, zip.identity)
    }

    private fun unsupportedOrIncomplete(channel: FileChannel): IOException {
        val length = channel.size()
        val header = ByteBuffer.allocate(4)
        while (header.hasRemaining()) {
            if (channel.read(header, header.position().toLong()) <= 0) return CheckFailed("ZIP 文件头不完整")
        }
        if (header.getInt(0) == 0x504b0304 && DirectZip.layout(channel, length) == null) {
            return CheckFailed("ZIP 中央目录损坏或不完整，请检查文件是否下载完成")
        }
        return IOException("暂不支持此文件，仅可检测普通单卷 ZIP（STORE 或 DEFLATE），目录或条目超限时无法检测")
    }
}
