package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyOutputLocationTest {
    private val local = "com.android.externalstorage.documents"

    @Test
    fun 内置卷区分授权根和真正的父目录() {
        assertEquals(OutputLocation("primary:", "结果"),
            CleanupDocuments.legacyOutputLocation(local, "primary:", "primary:结果"))
        assertEquals(OutputLocation("primary:下载/归档", "结果 (1)"),
            CleanupDocuments.legacyOutputLocation(local, "primary:下载", "primary:下载/归档/结果 (1)"))
    }

    @Test
    fun 外置卷保留原始卷标和目录名() {
        for (volume in listOf("A123-b45C", "1234ABCD5678EF90", "01234567-89ab-cdef-0123-456789abcdef")) {
            val parent = "$volume:Download"
            assertEquals(OutputLocation(parent, "archive"),
                CleanupDocuments.legacyOutputLocation(local, parent, "$parent/archive"))
        }
    }

    @Test
    fun 不接受其他提供方和授权目录外的路径() {
        assertNull(CleanupDocuments.legacyOutputLocation("other.documents", "primary:", "primary:结果"))
        for (id in listOf("primary:下载", "primary:下载2/结果", "primary:其他/结果", "ABCD-1234:下载/结果")) {
            assertNull(id, CleanupDocuments.legacyOutputLocation(local, "primary:下载", id))
        }
    }

    @Test
    fun 拒绝无法定位的卷和异常路径分量() {
        for (tree in listOf("", "primary", ":", "home:", "bad/volume:", "primary:目录/", "primary:../目录")) {
            val prefix = if (tree.endsWith(':')) tree else "$tree/"
            assertNull(tree, CleanupDocuments.legacyOutputLocation(local, tree, prefix + "结果"))
        }
        for (path in listOf("", "/x", "x/", "x//y", ".", "..", "a/../b", "./x", "a/ /b",
            "a\\b", "a:b", "a\u0000b", "a\nb")) {
            assertNull(path, CleanupDocuments.legacyOutputLocation(local, "primary:", "primary:$path"))
        }
    }
}
