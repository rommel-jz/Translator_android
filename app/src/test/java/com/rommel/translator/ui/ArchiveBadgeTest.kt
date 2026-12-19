package com.rommel.translator.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveBadgeTest {
    private fun file(name: String) = FileEntry("id", name, "application/octet-stream", 1, false)

    @Test fun `普通压缩包和压缩流按实际格式显示短标签`() {
        for ((name, label) in mapOf(
            "a.zip" to "ZIP", "a.RaR" to "RAR", "a.7z" to "7Z", "a.tar" to "TAR",
            "a.tar.gz" to "GZ", "a.tgz" to "GZ", "a.bz2" to "BZ2", "a.tbz2" to "BZ2",
            "a.tar.xz" to "XZ", "a.txz" to "XZ"
        )) assertEquals(name, label, file(name).archiveBadge())
    }

    @Test fun `分卷与下载器同名编号保留原格式`() {
        for ((name, label) in mapOf(
            "a.part03.rar" to "RAR", "a.r00" to "RAR", "a.Z02" to "ZIP",
            "a (1).zip" to "ZIP", "a.7z (1)（2）.001" to "7Z", "a.tar.gz.002" to "GZ"
        )) assertEquals(name, label, file(name).archiveBadge())
    }

    @Test fun `目录或名称无法确定压缩格式时不显示压缩标签`() {
        assertNull(file("a.zip").copy(isDir = true).archiveBadge())
        for (name in listOf("a.rar.jpg", "a.zip.mp4", "a.pdf", "a.apk", "a.001", "报告.2024", "无后缀")) {
            assertNull(name, file(name).archiveBadge())
        }
    }
}
