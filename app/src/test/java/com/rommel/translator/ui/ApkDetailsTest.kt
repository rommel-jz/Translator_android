package com.rommel.translator.ui

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class ApkDetailsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `版本号保持原值 缺少版本名时显示长版本代码`() {
        assertEquals("v1.2.3", apkVersion(" 1.2.3 ", 12))
        assertEquals("V5", apkVersion("V5", 10))
        assertEquals("测试版", apkVersion("测试版", 10))
        assertEquals("版本号 4294967297", apkVersion(null, 4294967297))
        assertEquals("", apkVersion(" ", 0))
    }

    @Test fun `安装包对比按长版本代码判断高低 不按版本名排序`() {
        assertEquals("安装包较新 · 已安装 v10", apkComparison(4294967297L, 4294967296L, "10"))
        assertEquals("安装包较旧 · 已安装 v1", apkComparison(4294967296L, 4294967297L, "1"))
        assertEquals("版本号相同 · 已安装 测试版", apkComparison(12L, 12L, "测试版"))
    }

    @Test fun `未查到已安装版本时不判定为新安装`() {
        assertEquals("无法确认已安装版本", apkComparison(12L, null, null))
        assertEquals("安装包较新 · 当前版本号 2", apkComparison(3L, 2L, null))
        assertEquals("安装包较旧 · 已安装 v15", apkComparison(14L, 15L, "15\u202e"))
    }

    @Test fun `应用名移除换行和方向覆盖字符 限制超长标签`() {
        assertEquals("前 后", apkText(" 前\n后\u202e "))
        assertEquals("", apkText(null))
        assertTrue(apkText("字".repeat(5000)).length <= 100)
    }

    @Test fun `按最长边采样并跳过不合法的图标尺寸`() {
        assertEquals(1, apkIconSample(48, 48))
        assertEquals(1, apkIconSample(96, 96))
        assertEquals(32, apkIconSample(256, 4096))
        assertNull(apkIconSample(-1, 108))
        assertNull(apkIconSample(0, 0))
        assertNull(apkIconSample(Int.MAX_VALUE, 10))
    }

    @Test fun `三 GB 安装包通过临时路径访问同一文件 不写第二份副本`() {
        val source = temp.newFile("游戏")
        RandomAccessFile(source, "rw").use { it.setLength(3L shl 30) }
        val alias = withApkPath(temp.root, source) { path ->
            assertTrue(path.endsWith(".apk"))
            if (File.separatorChar != '\\') assertTrue(Files.isSymbolicLink(File(path).toPath()))
            assertTrue(Files.isSameFile(File(path).toPath(), source.toPath()))
            assertEquals(3L shl 30, File(path).length())
            File(path)
        }
        assertFalse(alias.exists())
        assertEquals(listOf(source), temp.root.listFiles()!!.toList())
    }

    @Test fun `解析失败也移除临时路径 并保留安装包`() {
        val source = temp.newFile("source.apk").apply { writeText("invalid") }
        val result = runCatching {
            withApkPath(temp.root, source) { error("解析失败") }
        }
        assertTrue(result.isFailure)
        assertEquals(listOf(source), temp.root.listFiles()!!.toList())
        assertEquals("invalid", source.readText())
    }

    @Test fun `无法新建链接时仍可直接读取暂存安装包`() {
        val source = temp.newFile("game.apk")
        val full = temp.newFile("unavailable")
        val path = withApkPath(full, source) { it }
        assertEquals(source.absolutePath, path)
    }
}
