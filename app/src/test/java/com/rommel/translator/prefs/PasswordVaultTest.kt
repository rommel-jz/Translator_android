package com.rommel.translator.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordVaultTest {
    private val book = VaultContents(
        mapOf("first" to "shared", "second" to "shared", "third" to "unique"),
        listOf("unique", "shared")
    )

    @Test
    fun `删除最后一个引用时才移除共用密码`() {
        val remaining = book.without("first")
        assertEquals("shared", remaining.passwords["second"])
        assertEquals(listOf("unique", "shared"), remaining.common)
        assertEquals(listOf("unique"), remaining.without("second").common)
        assertTrue(remaining.without("second").without("third").common.isEmpty())
    }

    @Test
    fun `旧版本遗留的无引用密码不再保留`() {
        val history = listOf("removed", "unique", "shared", "older")
        assertEquals(book.common, VaultContents(book.passwords, history).common)
        assertTrue(VaultContents(emptyMap(), history).common.isEmpty())
    }

    @Test
    fun `更新同名记录时移除旧密码且保留其他引用`() {
        assertEquals(listOf("new", "shared"), book.withSaved("third", "new").common)
        assertEquals(listOf("new", "unique", "shared"), book.withSaved("first", "new").common)
        assertEquals(listOf("shared", "unique"), book.withSaved("first", "shared").common)
    }
}
