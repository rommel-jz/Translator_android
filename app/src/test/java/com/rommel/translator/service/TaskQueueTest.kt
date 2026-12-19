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
}
