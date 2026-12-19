package com.rommel.translator.service

import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ExtractState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class QueueSubmissionTest {
    @Before fun setUp() = ExtractStatus.reset()
    @After fun tearDown() = ExtractStatus.reset()

    @Test fun `保存期间监听收到恢复命令不能抢走同一批次`() {
        assertTrue(ExtractStatus.reserve())
        val saving = ExtractStatus.state.value
        assertTrue(saving.running)
        assertFalse(saving.canControl)
        assertFalse(ExtractStatus.reserve(recovering = true))
        assertEquals(saving, ExtractStatus.state.value)
    }

    @Test fun `界面与常驻监听同时恢复时只接收一次 任务接管前按钮不可用`() {
        assertTrue(ExtractStatus.reserve(recovering = true))
        assertFalse(ExtractStatus.reserve(recovering = true))
        assertFalse(ExtractStatus.reserve())
        assertFalse(ExtractStatus.state.value.canControl)
        val starting = ExtractState(running = true, stage = "准备解压")
        assertFalse(starting.canControl)
        val active = starting.copy(batchTotal = 1)
        assertTrue(active.canControl)
        assertTrue(active.copy(paused = true).canControl)
        assertFalse(active.copy(running = false).canControl)
    }

    @Test fun `手动提交和监听恢复并发时每轮只能有一个启动者`() = runBlocking {
        repeat(40) {
            ExtractStatus.reset()
            val gate = CompletableDeferred<Unit>()
            val submissions = List(8) { index ->
                async(Dispatchers.Default) {
                    gate.await()
                    ExtractStatus.reserve(recovering = index % 2 == 0)
                }
            }
            gate.complete(Unit)
            assertEquals(1, submissions.awaitAll().count { it })
        }
    }
}
