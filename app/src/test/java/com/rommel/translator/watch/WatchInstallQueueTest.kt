package com.rommel.translator.watch

import com.rommel.translator.archive.ExtractedApk
import org.junit.Assert.*
import org.junit.Test

class WatchInstallQueueTest {
    private fun apk(root: String) = ExtractedApk("$root/base.apk", "base.apk", 42, 123, root, root)
    private fun offer(root: String, token: String = "downloads") =
        PendingWatchInstall("$root.zip", token, apk(root))

    @Test fun `同批两个同名 APK 分别入队 后续批次不覆盖 等待期间追加不改变队首`() {
        val a = offer("a")
        val b = offer("b")
        val first = WatchInstallQueue().append(a)
        assertEquals(a, first.head)
        val queue = first.append(b).append(offer("c")).append(a)
        assertEquals(listOf(a, b, offer("c")), queue.items)
        assertSame(queue, queue.consume(b))
        assertEquals(b, queue.consume(a).head)
        assertEquals(b, queue.consume(a).consume(a).head)
    }

    @Test fun `单包核对通过就能申请安装 关闭安装 部分提取 多 APK 或元数据不完整不排队`() {
        val a = apk("a")
        fun candidate(enabled: Boolean = true, complete: Boolean = true, count: Int = 1,
                      apks: List<ExtractedApk> = listOf(a), token: String? = "downloads") =
            PendingWatchInstall.from("a.zip", token, enabled, complete, count, apks)
        assertEquals(offer("a"), candidate())
        assertNull(candidate(enabled = false))
        assertNull(candidate(complete = false))
        assertNull(candidate(count = 2))
        assertNull(candidate(apks = emptyList()))
        assertNull(candidate(apks = listOf(a.copy(modified = 0))))
        assertNull(candidate(apks = listOf(a.copy(size = 0))))
        assertNull(candidate(token = null))
    }

    @Test fun `撤销目录规则只移除该目录的等待项 不用旧通知消费新队首`() {
        val a = offer("a", "old")
        val b = offer("b")
        val queue = WatchInstallQueue(listOf(a, b)).allowed { it == "downloads" }
        assertEquals(b, queue.consume(a).head)
        assertNull(queue.allowed { false }.head)
    }

    @Test fun `原路径重新发布后只保留最新快照 旧核对结果不能消费新任务`() {
        val old = offer("a")
        val fresh = old.copy(apk = old.apk.copy(modified = old.apk.modified + 1))
        val queue = WatchInstallQueue(listOf(old, offer("b"))).append(fresh)
        assertEquals(listOf(offer("b"), fresh), queue.items)
        assertEquals(fresh, queue.consume(offer("b")).consume(old).head)
    }

    @Test fun `安装时能区分目录保留 部分提取 清单写入失败和正常登记`() {
        fun reason(allowed: Boolean = true, complete: Boolean = true, registered: Boolean = true) =
            installKeepReason(complete, allowed, true, true, registered)
        assertTrue(reason(allowed = false).contains("监听目录"))
        assertTrue(reason(complete = false).contains("完整"))
        assertTrue(reason(registered = false).contains("登记"))
        assertTrue(reason().isEmpty())
        assertTrue(installKeepReason(true, true, false, true, true).contains("原包"))
        assertTrue(installKeepReason(true, true, true, false, true).contains("未开启"))
    }
}
