package com.rommel.translator.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class UpdateDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private val primary = "https://primary.invalid/update.apk"
    private val backup = "https://backup.invalid/update.apk"
    private val a = UpdateInfo(225L, "0.22.5", primary, listOf(backup), "")
    private val b = a.copy(versionCode = 226L, versionName = "0.22.6")

    // 第一行代替 Android PackageManager 读取的元数据，后面的内容可以等长替换。
    private fun data(info: UpdateInfo, pkg: String = "com.rommel.translator") =
        "PK\u0003\u0004$pkg/${info.versionCode}\n".toByteArray() + ByteArray(1024 * 1024)

    private fun verifier(info: UpdateInfo): (File) -> Unit = { file ->
        val header = file.bufferedReader().use { it.readLine() }
        check(header == "PK\u0003\u0004com.rommel.translator/${info.versionCode}")
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private class Reply(
        private val bytes: ByteArray,
        private val length: Long = bytes.size.toLong(),
        private val broken: Boolean = false
    ) {
        private var closed = false
        private var disconnected = false

        fun open(): UpdateResponse {
            val input = object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (broken && available() == 0) throw IOException("断流")
                    return super.read(b, off, len)
                }

                override fun close() {
                    closed = true
                    super.close()
                }
            }
            return UpdateResponse(length, input) { disconnected = true }
        }

        fun assertReleased() {
            assertTrue("输入流未关闭", closed)
            assertTrue("连接未断开", disconnected)
        }
    }

    private suspend fun fetch(info: UpdateInfo, reply: Reply) =
        downloadUpdate(temp.root, info, listOf(primary), { reply.open() }, verifier(info))

    private suspend fun rejected(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("预期拒绝更新，实际异常为 $failure", failure is Exception && failure !is CancellationException)
    }

    private fun assertCache(vararg expected: File) {
        assertEquals(expected.toSet(), temp.root.walkTopDown().filter { it.isFile }.toSet())
    }

    @Test fun `新版断流或包信息不符时不覆盖上一版 也不能把上一版当作新版安装`() = runBlocking {
        val original = data(a)
        val first = Reply(original)
        val previous = fetch(a, first)
        first.assertReleased()
        assertEquals(a.versionCode, previous.versionCode)
        for (bad in listOf(
            Reply(data(b).copyOf(8192), original.size.toLong(), broken = true),
            Reply(data(a)),
            Reply(data(b, "different.app"))
        )) {
            rejected { fetch(b, bad) }
            bad.assertReleased()
            assertCache(previous.file)
            assertArrayEquals(original, previous.file.readBytes())
            assertEquals(previous.file, previous.checkFile(a, verifier(a)))
        }
        // 即使调用方校验器宽松，已验证的版本仍必须和当前清单匹配。
        rejected { previous.checkFile(b) {} }
    }

    @Test fun `无清单摘要时重装仍复验包信息并检测等长同时间的缓存替换`() = runBlocking {
        val saved = fetch(a, Reply(data(a)))
        var checks = 0
        assertEquals(saved.file, saved.checkFile(a) { checks++; verifier(a)(it) })
        assertEquals(1, checks)
        val mtime = saved.file.lastModified()
        saved.file.writeBytes(data(a).apply { this[lastIndex] = 1 })
        assertTrue(saved.file.setLastModified(mtime))
        rejected { saved.checkFile(a, verifier(a)) }
    }

    @Test fun `下载中用户取消立即退出 不轮换镜像或留下临时文件`() = runBlocking {
        val attempted = mutableListOf<String>()
        val reply = Reply(data(b))
        val failure = runCatching {
            downloadUpdate(temp.root, b, listOf(primary, backup), { url ->
                attempted += url
                reply.open()
            }, verifier(b)) { _, done ->
                if (done > 0) throw CancellationException("取消下载")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf(primary), attempted)
        reply.assertReleased()
        assertCache()
    }

    @Test fun `已知长度下载中断 切换到未知长度镜像时清空旧百分比和字节数`() = runBlocking {
        val bytes = data(b)
        val first = Reply(bytes.copyOf(600 * 1024), bytes.size.toLong(), broken = true)
        val second = Reply(bytes, -1L)
        val attempted = mutableListOf<String>()
        val progress = mutableListOf<Pair<Int, Long>>()
        val result = downloadUpdate(temp.root, b, listOf(primary, backup), { url ->
            attempted += url
            if (url == primary) first.open() else second.open()
        }, verifier(b)) { percent, done -> progress += percent to done }
        assertEquals(listOf(primary, backup), attempted)
        first.assertReleased()
        second.assertReleased()
        val advanced = progress.indexOfFirst { it.first in 1..99 && it.second > 0 }
        assertTrue(advanced >= 0)
        val reset = progress.lastIndexOf(-1 to 0L)
        assertTrue("没有重置镜像进度：$progress", reset > advanced)
        assertEquals(100 to bytes.size.toLong(), progress.last())
        assertArrayEquals(bytes, result.file.readBytes())
        assertCache(result.file)
    }

    @Test fun `响应长度与实际字节不符时长短都拒绝`() = runBlocking {
        val bytes = data(b)
        for (length in listOf(bytes.size - 1L, bytes.size + 1L)) {
            val reply = Reply(bytes, length)
            rejected { fetch(b, reply) }
            reply.assertReleased()
            assertCache()
        }
    }

    @Test fun `包信息相同但清单 SHA256 不符时拒绝 摘要匹配时允许安装`() = runBlocking {
        val bytes = data(b)
        val info = b.copy(apkSha256 = sha256(bytes))
        val wrong = Reply(bytes.copyOf().apply { this[lastIndex] = 1 })
        rejected { fetch(info, wrong) }
        wrong.assertReleased()
        assertCache()
        val good = Reply(bytes)
        val saved = fetch(info, good)
        good.assertReleased()
        assertArrayEquals(bytes, saved.checkFile(info, verifier(info)).readBytes())
        assertCache(saved.file)
    }
}
