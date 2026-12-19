package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveFixtures
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipFile

class ApkMetadataTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `不能重开文档时仅向系统提供清单且及时清除缓存`() {
        val apk = temp.newFile("payload.apk")
        val manifest = "metadata".toByteArray()
        ArchiveFixtures.writeZip(apk, mapOf("assets/data" to ByteArray(200000),
            "AndroidManifest.xml" to manifest, "classes.dex" to byteArrayOf(9)))
        val result = apk.inputStream().use { source ->
            withApkMetadata(temp.root, source.channel) { stub ->
                ZipFile(stub).use { zip ->
                    assertEquals(1, zip.size())
                    assertArrayEquals(manifest, zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
                }
                stub
            }
        }
        assertNotNull(result)
        assertFalse(result!!.exists())
        assertTrue(apk.exists())
    }

    @Test fun `没有清单或清单过大时保持文件名回退`() {
        for (name in listOf("not-manifest", "AndroidManifest.xml")) {
            val apk = temp.newFile()
            ArchiveFixtures.writeZip(apk, mapOf(name to ByteArray(3 * 1024 * 1024)))
            assertNull(apk.inputStream().use { source ->
                withApkMetadata(temp.root, source.channel) { fail("不应调用解析器") }
            })
        }
    }
}
