package com.rommel.translator.service

import com.rommel.translator.archive.BatchProgress
import org.junit.Assert.*
import org.junit.Test

class TaskQueueTest {
    private val queue = listOf("done", "running", "first", "second")

    @Test fun `只能操作尚未开始的请求`() {
        assertNull(editWaiting(queue, 1, 0, null))
        assertNull(editWaiting(queue, 1, 1, 1))
        assertNull(editWaiting(queue, 1, 2, -1))
        assertNull(editWaiting(queue, 1, 3, 1))
        assertNull(editWaiting(queue, 1, -1, null))
    }

    @Test fun `移动和移除不改变进行中的任务或旧快照`() {
        val moved = editWaiting(queue, 1, 3, -1)!!
        assertEquals(listOf("done", "running", "second", "first"), moved)
        assertEquals(listOf("done", "running", "second"), editWaiting(moved, 1, 3, null))
        assertEquals("first", queue[2])
    }

    @Test fun `取消当前不进失败重试或自动安装 后续错误仍指向正确下标`() {
        val stats = BatchProgress().skip().advance("a", null).advance("b", "失败")
        assertEquals(1, stats.succeeded)
        assertEquals(1, stats.failed)
        assertEquals(1, stats.cancelled)
        assertEquals(3, stats.completed)
        assertEquals(listOf(2), stats.retryItems { index, _ -> index })
        assertFalse(stats.shouldOfferInstall(true, 1))
    }

    @Test fun `取消刚确认就被杀掉 重启后跳过当前且不跳过追加项`() {
        var disk = BatchProgress().advance("a", "失败")
        assertTrue(disk.cancelCurrent(1) { disk = it; true })
        // 进程在解码器抛出取消异常前退出，只能依赖持久游标。
        val restored = disk.copy()
        assertEquals(2, restored.completed)
        assertEquals(1, restored.cancelled)
        assertEquals(listOf("first", "second"), queue.drop(restored.completed))
        assertEquals(listOf(0), restored.retryItems { index, _ -> index })
        assertFalse(restored.shouldOfferInstall(true, 1))
        assertTrue(restored.cancelCurrent(2) { disk = it; true })
        assertEquals(3, disk.completed)
        assertEquals(2, disk.cancelled)
    }

    @Test fun `单项取消后重启不能重跑 过期取消不能跳过下一项`() {
        var disk = BatchProgress()
        assertTrue(disk.cancelCurrent(0) { disk = it; true })
        assertEquals(1, disk.completed)
        assertEquals(1, disk.cancelled)
        assertFalse(disk.cancelCurrent(0) { error("不能重复持久化同一次取消") })
        assertFalse(disk.cancelCurrent(2) { error("不能越过下一项") })
        assertFalse(disk.cancelCurrent(1) { false })
        assertEquals(1, disk.completed)
    }
}
