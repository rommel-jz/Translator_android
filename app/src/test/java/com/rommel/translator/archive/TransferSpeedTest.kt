package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferSpeedTest {
    @get:Rule val temp = TemporaryFolder()
    private val mib = 1024L * 1024

    @Test fun `首个样本不报速度和时间 后续按实际传输字节估算`() {
        val meter = TransferSpeed()
        assertNull(meter.sample(mib, 10 * mib, 1_000))
        assertNull(meter.sample(2 * mib, 10 * mib, 1_020))
        val result = meter.sample(3 * mib, 10 * mib, 2_000)!!
        assertEquals(2 * mib, result.bytesPerSecond)
        assertEquals(4L, result.secondsLeft)
        assertTrue(result.label().contains("2.0 MB/s"))
    }

    @Test fun `暂停恢复和阶段变化均重新采样 不将暂停时间计入速度`() {
        val meter = TransferSpeed()
        meter.sample(0, 1_000_000, 0)
        assertNotNull(meter.sample(500_000, 1_000_000, 1_000))
        meter.reset()
        assertNull(meter.sample(500_000, 1_000_000, 400_000))
        assertEquals(100_000L, meter.sample(600_000, 1_000_000, 401_000)!!.bytesPerSecond)
        assertNull(meter.sample(0, 7_000_000, 402_000))
        assertFalse(meter.sample(100_000, 7_000_000, 403_000)!!.label().contains("0 秒"))
    }

    @Test fun `总量未知只给速度 多 GB 不溢出 完成后不显示剩余`() {
        val meter = TransferSpeed()
        meter.sample(0, 0, 1_000)
        val noTotal = meter.sample(1L shl 33, 0, 2_000)!!
        assertEquals(1L shl 33, noTotal.bytesPerSecond)
        assertNull(noTotal.secondsLeft)
        assertFalse(noTotal.label().contains("剩余"))
        meter.reset()
        meter.sample(0, 1L shl 34, 3_000)
        assertNull(meter.sample(1L shl 34, 1L shl 34, 4_000)!!.secondsLeft)
    }

    @Test fun `ZIP 和 7z 的速度按分块累计字节计算`() {
        val contents = mapOf("a" to ByteArray(370000), "b" to ByteArray(810000))
        for (format in listOf(ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z)) {
            val input = temp.newFile()
            if (format == ArchiveFormat.ZIP) ArchiveFixtures.writeZip(input, contents)
            else ArchiveFixtures.write7z(input, contents, dictionarySize = 65536)
            var previous = 0L
            var reports = 0
            ArchiveExtractor.extract(input, format, input.name, null, temp.newFolder(), onBytes = { done, total ->
                assertEquals(1_180_000L, total)
                assertTrue(done >= previous && done <= total)
                previous = done
                reports++
            }) { _, _ -> }
            assertEquals(1_180_000L, previous)
            assertTrue(reports > 2)
        }
    }
}
