package com.rommel.translator.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SourceLedgerTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "sources.bin")
    private val key = "provider\u0000primary:下载/游戏.zip"

    @Test
    fun 同一文档只使消费前的清单失效() {
        val first = SourceLedger(file)
        val other = SourceLedger(file)
        assertEquals(0L, first.generation())
        assertTrue(other.permits(key, 0))
        assertTrue(first.claim(key, 0))
        assertFalse(other.permits(key, 0))
        assertFalse(other.claim(key, 0))
        assertTrue(other.claim("另一份", 0))
        assertTrue(first.permits(key, 1))
        assertFalse(first.permits("另一份", 1))
        assertTrue(first.claim(key, 1))
        assertEquals(3L, other.generation())
        assertFalse(other.permits(key, 2))
        assertTrue(other.permits(key, 3))
    }

    @Test
    fun 仅凭已落盘内容可以恢复且不会重放() {
        val before = SourceLedger(file)
        assertTrue(before.claim(key, 0))
        val copy = file.copyTo(File(temp.root, "reopened.bin"))
        val reopened = SourceLedger(copy)
        assertEquals(1L, reopened.generation())
        assertFalse(reopened.claim(key, 0))
        assertTrue(reopened.claim("分卷二", 0))
        assertTrue(reopened.claim(key, 1))
    }

    @Test
    fun 记录消失后不能将已有清单当作首次运行() {
        assertTrue(SourceLedger(file).claim(key, 0))
        assertTrue(file.delete())
        val ledger = SourceLedger(file)
        assertNull(ledger.generation())
        assertFalse(ledger.permits(key, 0))
        assertFalse(ledger.claim(key, 0))
        assertFalse(file.exists())
    }

    @Test
    fun 仅保留最近一轮的文档代次() {
        val ledger = SourceLedger(file)
        assertTrue(ledger.claim(key, 0))
        val size = file.length()
        repeat(8) { index ->
            assertTrue(ledger.claim(key, index + 1L))
            assertFalse(ledger.permits(key, index + 1L))
            assertEquals(size, file.length())
        }
        assertEquals(9L, ledger.generation())
    }

    @Test
    fun 多个实例并发不会重复领取或丢失其他分卷() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val calls = List(32) { i ->
                pool.submit<Boolean> {
                    val ledger = SourceLedger(file)
                    start.await()
                    ledger.claim(if (i % 2 == 0) key else "卷$i", 0)
                }
            }
            start.countDown()
            assertEquals(17, calls.count { it.get(10, TimeUnit.SECONDS) })
            val reader = SourceLedger(file)
            assertEquals(17L, reader.generation())
            assertFalse(reader.permits(key, 0))
            for (i in 1..31 step 2) assertFalse(reader.permits("卷$i", 0))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun 空键和不可能的快照代次一律拒绝() {
        val ledger = SourceLedger(file)
        for ((id, generation) in listOf("" to 0L, " " to 0L, key to -1L, key to 1L, key to Long.MAX_VALUE)) {
            assertFalse(ledger.permits(id, generation))
            assertFalse(ledger.claim(id, generation))
        }
        assertEquals(0L, ledger.generation())
    }

    @Test
    fun 截断追加及等长损坏时不准删除也不重置原始记录() {
        val ledger = SourceLedger(file)
        assertTrue(ledger.claim(key, 0))
        val original = file.readBytes()
        val changed = original.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        for (bad in listOf(changed, original.copyOf(original.size - 1), original + 0.toByte(), byteArrayOf())) {
            file.writeBytes(bad)
            assertNull(ledger.generation())
            assertFalse(ledger.permits("另一个", 0))
            assertFalse(SourceLedger(file).claim("另一个", 0))
            assertArrayEquals(bad, file.readBytes())
        }
    }

    @Test
    fun 无法建立记录时不放行() {
        for (path in listOf(temp.newFolder(), File(temp.newFile(), "sources.bin"))) {
            val ledger = SourceLedger(path)
            assertNull(ledger.generation())
            assertFalse(ledger.permits(key, 0))
            assertFalse(ledger.claim(key, 0))
        }
    }
}
