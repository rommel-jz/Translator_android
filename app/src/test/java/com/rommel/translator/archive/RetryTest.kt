package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test

class RetryTest {
    @Test fun `单包收尾时被系统中断 重开后保留本次完成状态`() {
        val done = BatchProgress().advance("a.zip", null).restoredSingleState("a.zip")
        assertEquals(100, done.percent)
        assertTrue(done.done)
        assertEquals("a.zip", done.archiveName)
        assertFalse(done.autoInstallPending)
        assertNull(done.sourceDeletePlan)
        val stopped = BatchProgress().skip().restoredSingleState("a.zip")
        assertEquals("已取消", stopped.stage)
        assertFalse(stopped.done)
        val failed = BatchProgress().advance("a.zip", "空间不足").restoredSingleState("a.zip")
        assertFalse(failed.done)
        assertTrue(failed.error.orEmpty().contains("空间不足"))
    }
    @Test fun restoreOnlyFailuresByPositionEvenWhenNamesMatch() {
        val progress = BatchProgress()
            .advance("a.zip", null)
            .advance("a.zip", "密码错误")
            .advance("b.zip", null, partial = true)
            .advance("b.zip", "空间不足")
        val restored = BatchProgress(completed = progress.completed, failed = progress.failed,
            retryState = progress.retryState)
        assertEquals(listOf(1 to true, 3 to false), restored.retryItems { i, password -> i to password })
    }

    @Test fun includeFailuresBeyondShortSummary() {
        var progress = BatchProgress()
        repeat(12) { progress = progress.advance("file.zip", "出错") }
        assertEquals(3, progress.details.size)
        assertEquals((0..11).toList(), progress.retryItems { i, _ -> i })
    }

    @Test fun legacyQueueDoesNotRetryUnknownEntriesOrExposeMessages() {
        val progress = BatchProgress(completed = 8, failed = 2).advance("a.zip", "password required: abc")
        assertEquals(listOf(8 to true), progress.retryItems { i, password -> i to password })
        assertFalse(progress.retryState.contains("abc"))
    }

    @Test fun pasteRemovesLineEndingsButKeepsSpaces() {
        assertEquals(" 123 ", pastedPassword(" 123 \r\n"))
        assertNull(pastedPassword(null))
        assertNull(pastedPassword("\r\n"))
        assertNull(pastedPassword("abc\nsecond"))
    }
}
