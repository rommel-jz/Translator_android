package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class OutputFilesTest {
    @Test
    fun `解压目录和外部保存保留同名旧文件 并区分扩展名`() {
        val names = setOf("AZ.7z_extracted", "AZ.7z_extracted (1)", "游戏.zip", "游戏 (1).zip", ".nomedia")
        assertEquals("AZ.7z_extracted (2)", availableName(names, "AZ.7z_extracted", true))
        assertEquals("游戏 (2).zip", availableName(names, "游戏.zip", false))
        assertEquals(".nomedia (1)", availableName(names, ".nomedia", false))
        assertEquals("新文件.txt", availableName(names, "新文件.txt", false))
    }

    @Test
    fun `解压阶段百分比按正确区间增长`() {
        for (base in listOf(10, 30)) {
            val progress = (0..100).map { extractionProgress(base, it) }
            assertEquals(base, progress.first())
            assertEquals((base + 80) / 2, progress[50])
            assertEquals(80, progress.last())
            assertEquals(progress.sorted(), progress)
        }
    }

    @Test
    fun `写入单个文件也有中间进度 读取中断不能当作写入完成`() {
        val data = ByteArray(600_000) { it.toByte() }
        val dest = ByteArrayOutputStream()
        val progress = mutableListOf<Long>()
        copyOutput(data.inputStream(), dest, data.size.toLong()) { progress.add(it) }
        assertArrayEquals(data, dest.toByteArray())
        assertTrue(progress.size > 1)
        assertEquals(data.size.toLong(), progress.last())
        assertThrows(IllegalStateException::class.java) {
            copyOutput(byteArrayOf(0).inputStream(), ByteArrayOutputStream(), 5L) {}
        }
    }
}
