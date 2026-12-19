package com.rommel.translator.ui

import android.content.pm.PackageInstaller
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class ApkSessionTest {
    @Test
    fun `只有已绑定的系统安装会话明确成功才能触发清理`() {
        assertEquals(InstallAction.IGNORE, installAction(18, 19, PackageInstaller.STATUS_SUCCESS))
        assertEquals(InstallAction.IGNORE, installAction(-1, -1, PackageInstaller.STATUS_SUCCESS))
        assertEquals(InstallAction.CONFIRM, installAction(18, 18, PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals(InstallAction.KEEP, installAction(18, 18, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(InstallAction.KEEP, installAction(18, 18, PackageInstaller.STATUS_FAILURE_STORAGE))
        assertEquals(InstallAction.KEEP, installAction(18, 18, Int.MIN_VALUE))
        assertEquals(InstallAction.CLEAN, installAction(18, 18, PackageInstaller.STATUS_SUCCESS))
    }

    @Test
    fun `超过两 GB 的 APK 用小缓冲区直接写到安装会话`() = runBlocking {
        val size = 3L * 1024 * 1024 * 1024 + 51
        var remaining = size
        var written = 0L
        val input = object : InputStream() {
            override fun read(): Int = error("应分块读取")
            override fun read(buf: ByteArray, offset: Int, len: Int): Int {
                assertTrue(buf.size <= 65536)
                if (remaining == 0L) return -1
                val n = minOf(remaining, len.toLong()).toInt()
                remaining -= n
                return n
            }
        }
        val output = object : OutputStream() {
            override fun write(byte: Int) = error("应分块写入")
            override fun write(buf: ByteArray, offset: Int, len: Int) { written += len }
        }
        val progress = mutableListOf<Int>()
        copyApkToSession(input, output, size) { progress.add(it) }
        assertEquals(size, written)
        assertEquals(100, progress.last())
        assertTrue(progress.size <= 101)
    }

    @Test
    fun `安装包被截断不得提交`() = runBlocking {
        val error = runCatching {
            copyApkToSession(byteArrayOf(0, 1).inputStream(), ByteArrayOutputStream(), 100) {}
        }.exceptionOrNull()
        assertTrue(error is IOException)
    }
}
