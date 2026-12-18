package com.rommel.translator.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PasswordCrackerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `候选密码包含中英文数字且不重复 长度不超过10`() {
        val list = PasswordCracker.candidates(
            "我的压缩包.zip",
            PasswordCracker.Options(maxDigits = 2, maxLowercase = 2)
        ).toList()
        assertEquals("候选不应重复", list.size, list.toSet().size)
        assertTrue("长度不能超过 10", list.all { it.length in 1..10 })
        assertTrue(list.contains("我爱你"))
        assertTrue(list.contains("woaini"))
        assertTrue(list.contains("123456"))
        assertTrue(list.contains("password"))
        assertTrue("应穷举两位数字", list.contains("07"))
        assertTrue("应穷举两位小写字母", list.contains("zz"))
    }

    @Test
    fun `压缩包名会作为候选来源`() {
        val list = PasswordCracker.candidates(
            "game.zip",
            PasswordCracker.Options(maxDigits = 0, maxLowercase = 0)
        ).toList()
        assertTrue(list.contains("game"))
        assertTrue(list.contains("GAME"))
        assertTrue(list.contains("game123"))
        assertTrue(list.contains("game520"))
    }

    @Test
    fun `密码本里的常用密码优先尝试且原样保留`() {
        val list = PasswordCracker.candidates(
            "game.zip",
            PasswordCracker.Options(
                maxDigits = 0, maxLowercase = 0,
                preferred = listOf("My-Saved#Pwd9", "woaini", "x".repeat(80))
            )
        ).take(2).toList()
        assertEquals(listOf("My-Saved#Pwd9", "woaini"), list)
        assertFalse(list.contains("x".repeat(80)))
    }

    @Test
    fun `AES 加密 ZIP 可找出常见弱口令`() {
        val dir = temp.newFolder("crack-aes")
        val archive = File(dir, "secret.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "secret.txt", "top-secret".toByteArray(), password = "123456", aes = true
        )
        val res = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "secret.zip",
            options = PasswordCracker.Options(maxDigits = 0, maxLowercase = 0)
        )
        assertEquals("123456", res.password)
        assertTrue(res.tried > 0)
    }

    @Test
    fun `传统加密 ZIP 密码错误不会误判`() {
        val dir = temp.newFolder("crack-zipcrypto")
        val archive = File(dir, "legacy.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "legacy.txt", "legacy-data".toByteArray(), password = "k3nZ9pQ2", aes = false
        )
        val res = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "legacy.zip",
            options = PasswordCracker.Options(
                includeDictionary = false, maxDigits = 0, maxLowercase = 0, extra = listOf("k3nZ9pQ2")
            )
        )
        assertEquals("k3nZ9pQ2", res.password)

        val wrong = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "legacy.zip",
            options = PasswordCracker.Options(
                includeDictionary = false, maxDigits = 2, maxLowercase = 2, extra = listOf("wrongpass")
            )
        )
        assertNull(wrong.password)
        assertTrue("应尝试全部候选", wrong.tried > 500)
    }

    @Test
    fun `加密 RAR4 与 RAR5 可验证候选密码`() {
        val dir = temp.newFolder("crack-rar")
        listOf(
            "rar4-encrypted-junrar.rar" to "sample4.rar",
            "rar5-encrypted-junrar.rar" to "sample5.rar"
        ).forEach { (resource, name) ->
            val archive = File(dir, name)
            ArchiveFixtures.copyResource("samples/rar/$resource", archive)
            val ok = PasswordCracker.crack(
                archive, ArchiveFormat.RAR, name,
                options = PasswordCracker.Options(
                    includeDictionary = false, maxDigits = 0, maxLowercase = 0, extra = listOf("junrar")
                )
            )
            assertEquals("$name 应识别出密码", "junrar", ok.password)

            val fail = PasswordCracker.crack(
                archive, ArchiveFormat.RAR, name,
                options = PasswordCracker.Options(
                    includeDictionary = false, maxDigits = 0, maxLowercase = 0, extra = listOf("wrongpass")
                )
            )
            assertNull("$name 错误候选不应通过", fail.password)
            assertTrue("$name 应尝试候选", fail.tried > 0)
        }
    }

    @Test
    fun `未加密压缩包不做密码尝试`() {
        val dir = temp.newFolder("crack-plain")
        val zip = File(dir, "plain.zip")
        ArchiveFixtures.writeZip(zip, mapOf("a.txt" to "a".toByteArray()))
        val zipRes = PasswordCracker.crack(
            zip, ArchiveFormat.ZIP, "plain.zip",
            options = PasswordCracker.Options(maxDigits = 1, maxLowercase = 1)
        )
        assertNull(zipRes.password)
        assertEquals(0, zipRes.tried)

        val seven = File(dir, "plain.7z")
        ArchiveFixtures.write7z(seven, mapOf("a.txt" to "a".toByteArray()))
        val sevenRes = PasswordCracker.crack(
            seven, ArchiveFormat.SEVEN_Z, "plain.7z",
            options = PasswordCracker.Options(maxDigits = 1, maxLowercase = 1)
        )
        assertNull(sevenRes.password)
        assertEquals(0, sevenRes.tried)
    }

    @Test
    fun `找到密码时可通过实际解压校验`() {
        val dir = temp.newFolder("crack-extract")
        val archive = File(dir, "note.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "note.txt", "hello-crack".toByteArray(), password = "love520", aes = true
        )
        val res = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "note.zip",
            options = PasswordCracker.Options(maxDigits = 0, maxLowercase = 0)
        )
        assertNotNull(res.password)
        val dest = File(dir, "out")
        ArchiveExtractor.extract(archive, ArchiveFormat.ZIP, "note.zip", res.password, dest) { _, _ -> }
        assertEquals("hello-crack", File(dest, "note.txt").readText())
        assertFalse(res.password!!.length > PasswordCracker.MAX_LENGTH)
    }

    @Test
    fun `onlyPreferred 只尝试密码本中的密码 不做字典与穷举`() {
        val options = PasswordCracker.Options(
            onlyPreferred = true,
            preferred = listOf("saved-one", "saved-two")
        )
        assertEquals(
            listOf("saved-one", "saved-two"),
            PasswordCracker.candidates("game.zip", options).toList()
        )
        assertEquals(2, PasswordCracker.estimateTotal("game.zip", options))

        val dir = temp.newFolder("crack-only-preferred")
        val archive = File(dir, "secret.zip")
        ArchiveFixtures.writeEncryptedZip(
            archive, "secret.txt", "top-secret".toByteArray(), password = "123456", aes = true
        )
        // "123456" 原本在内置弱口令字典里，但 onlyPreferred 模式不应尝试它
        val miss = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "secret.zip",
            options = PasswordCracker.Options(onlyPreferred = true, preferred = listOf("not-it"))
        )
        assertNull(miss.password)
        assertEquals(1, miss.tried)
        assertTrue(miss.encrypted)

        val hit = PasswordCracker.crack(
            archive, ArchiveFormat.ZIP, "secret.zip",
            options = PasswordCracker.Options(
                onlyPreferred = true,
                preferred = listOf("not-it", "123456")
            )
        )
        assertEquals("123456", hit.password)
        assertEquals(2, hit.tried)
    }
}
