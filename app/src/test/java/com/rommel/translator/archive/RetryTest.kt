package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test

class RetryTest {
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
