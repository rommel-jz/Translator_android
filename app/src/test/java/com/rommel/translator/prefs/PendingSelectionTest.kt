package com.rommel.translator.prefs

import com.rommel.translator.archive.PreviewEntry
import org.junit.Assert.*
import org.junit.Test

class PendingSelectionTest {
    private val file = PreviewEntry("资料/说明.txt", 4_294_967_297L, index = 251)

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
        for (bad in listOf(file.copy(index = -1), file.copy(size = -1), file.copy(name = ""))) {
            assertThrows(IllegalArgumentException::class.java) { PendingExtractStore.checkedSelection(1, listOf(bad)) }
        }
    }
}
