package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test

class RetryTest {
    @Test fun passwordWaitSurvivesRestartWithoutBlockingTheNextArchive() {
        val waiting = BatchProgress().waitForPassword()
        val single = waiting.restoredSingleState("资料.zip")
        assertEquals("等待输入密码", single.stage)
        assertFalse(single.done)
        assertNull(single.error)
        val mixed = waiting.advance("普通.zip", null).waitForDownload().advance("损坏.zip", "校验失败")
        val restored = BatchProgress(completed = mixed.completed, retryState = mixed.retryState, failed = mixed.failed)
        assertEquals(1, restored.passwordCount)
        assertEquals(1, restored.succeeded)
        assertEquals(1, restored.failed)
        assertTrue(restored.summary(4).contains("待输入密码 1"))
        assertEquals(listOf(3 to false), restored.retryItems { i, password -> i to password })
        assertFalse(waiting.advance("普通.zip", null).shouldOfferInstall(true, 1))
    }

    @Test fun onlyDefiniteEncryptionRequestsInput() {
        assertFalse(java.io.IOException("CRC 校验失败：password.txt").needsArchivePassword())
        assertFalse(java.io.IOException("缺少分卷或密码错误").needsArchivePassword())
        assertFalse(org.tukaani.xz.MemoryLimitException(260000, 192000).needsArchivePassword())
        assertTrue(java.io.IOException(org.apache.commons.compress.PasswordRequiredException("file.7z")).needsArchivePassword())
    }

    @Test fun `下载等待不算完成失败或取消 恢复单包和批量进度时保留原下标`() {
        val waiting = BatchProgress().waitForDownload()
        val single = waiting.restoredSingleState("a.zip")
        assertEquals("等待下载完成", single.stage)
        assertFalse(single.done)
        assertNull(single.error)
        assertFalse(waiting.advance("b.zip", null).shouldOfferInstall(true, 1))
        val mixed = waiting.advance("b.zip", null).skip().advance("d.zip", "空间不足")
        assertEquals(4, mixed.completed)
        assertEquals(1, mixed.succeeded)
        assertEquals(1, mixed.cancelled)
        assertEquals(1, mixed.failed)
        assertTrue(mixed.summary(4).contains("等待下载 1"))
        assertEquals(listOf(3), mixed.retryItems { index, _ -> index })
    }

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
