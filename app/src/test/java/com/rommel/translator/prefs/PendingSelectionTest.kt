package com.rommel.translator.prefs

import com.rommel.translator.archive.PreviewEntry
import org.junit.Assert.*
import org.junit.Test

class PendingSelectionTest {
    private val file = PreviewEntry("资料/说明.txt", 4_294_967_297L, index = 251)

    @Test fun `选择任务保存和恢复保留完整 ZIP 校验值且兼容旧清单`() {
        for (value in listOf(null, 0L, 0xffff_ffffL)) {
            val expected = file.copy(zipCrc32 = value)
            val fields = PendingExtractStore.selectionFields(expected)
            assertEquals(value != null, fields.containsKey("zipCrc32"))
            assertEquals(expected, PendingExtractStore.readSelectedEntry(fields::get))
        }
        val fields = PendingExtractStore.selectionFields(file) + ("zipCrc32" to 123)
        assertEquals(123L, PendingExtractStore.readSelectedEntry(fields::get).zipCrc32)
        assertThrows(IllegalStateException::class.java) {
            PendingExtractStore.readSelectedEntry((fields + ("zipCrc32" to "123"))::get)
        }
    }

    @Test fun `首次入队或推进失败时停止并撤销旧待办 不在重启时重放`() {
        var cleared = false
        PendingExtractStore.persistOrAbort({ true }) { cleared = true }
        assertFalse(cleared)
        for (write in listOf<() -> Boolean>({ false }, { error("无法写入") })) {
            cleared = false
            val error = assertThrows(IllegalStateException::class.java) {
                PendingExtractStore.persistOrAbort(write) { cleared = true }
            }
            assertTrue(cleared)
            assertTrue(error.message.orEmpty().contains("保存"))
        }
    }

    @Test fun `只有整包标记且没有选择清单才按整包恢复`() {
        assertNull(PendingExtractStore.checkedSelection(0, null))
        assertEquals(listOf(file), PendingExtractStore.checkedSelection(1, listOf(file)))
        assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(1, null) }
        assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(0, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(0, listOf(file)) }
    }

    @Test fun `选择清单缺项 重复或格式错误时不能恢复`() {
        assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(2, listOf(file)) }
        assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(2, listOf(file, file)) }
        for (bad in listOf(file.copy(index = -1), file.copy(size = -1), file.copy(name = ""),
            file.copy(zipCrc32 = -1), file.copy(zipCrc32 = 0x1_0000_0000L))) {
            assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(1, listOf(bad)) }
        }
    }
}
