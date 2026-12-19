package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException

class ZipPublisherTest {
    @get:Rule val tmp = TemporaryFolder()
    private val zip get() = File(tmp.root, "game.zip")
    private val log get() = ZipCheckpoint(File(tmp.root, "private/job"))
    private val root get() = File(tmp.root, "game")
    private val created = mutableListOf<String>()
    private var space = Long.MAX_VALUE
    private var crashAfterRename = false
    private val incomplete = mutableListOf<String>()
    private class Killed : Error()

    private val target = object : ZipDestination {
        override fun newTitle() = availableName(tmp.root.list()!!.toSet(), "game", true)
        override fun root(title: String) = File(tmp.root, title).path
        override fun child(parent: String, name: String) = File(parent, name).path
        override fun childNames(parent: String) = File(parent).list()!!.toSet()
        override fun isDirectory(uri: String): Boolean {
            // Android 14 的 SAF 在查询不存在的目标 URI 时可能直接拒绝访问。
            if (!File(uri).exists()) throw SecurityException("无法确认不存在的文档属于目录树")
            return File(uri).isDirectory
        }
        override fun create(uri: String, directory: Boolean) {
            check(if (directory) File(uri).mkdir() else File(uri).createNewFile())
            created += uri
        }
        override fun snapshot(uri: String) = File(uri).takeIf { it.isFile }?.let {
            TrackedFile(uri, it.name, it.length(), it.lastModified())
        }
        override fun input(uri: String) = File(uri).inputStream()
        override fun append(uri: String) = FileOutputStream(uri, true)
        override fun publish(temp: String, dest: String) {
            check(!File(dest).exists() && File(temp).renameTo(File(dest)))
            if (crashAfterRename) throw Killed()
        }
        override fun discard(uri: String) = File(uri).delete()
        override fun checkSpace(remaining: Long) { check(remaining <= space) }
    }

    private fun extract(progress: (String, Long) -> Unit = { _, _ -> }) = zip.inputStream().use { stream ->
        val source = requireNotNull(DirectZip.open(stream.channel) {})
        ZipPublisher(source, target, log).run(
            "source", onIncomplete = { incomplete += it }, onProgress = { name, done, _ -> progress(name, done) }
        )
    }

    @Test fun `恢复100项时核对并跳过已完成文件且仅计算剩余空间`() {
        val data = ByteArray(200_000) { it.toByte() }
        val entries = (1..100).associate { "dir/$it.bin" to data } + ("empty/" to byteArrayOf())
        ArchiveFixtures.writeZip(zip, entries)
        assertThrows(Killed::class.java) {
            extract { name, bytes -> if (name == "dir/70.bin" && bytes > 69L * data.size) throw Killed() }
        }
        assertEquals(69, log.read()!!.records.count { !it.directory })
        assertEquals("dir/70.bin", log.read()!!.pending!!.path)
        created.clear()
        space = 31L * data.size
        val result = extract()
        assertEquals(69, result.resumed)
        assertEquals(30, created.count { it.endsWith(".part") })
        assertTrue(root.resolve("empty").isDirectory)
        assertEquals(100, root.walk().count { it.isFile })
        assertFalse(File(tmp.root, "game (1)").exists())
        entries.filterKeys { !it.endsWith('/') }.forEach { (path, value) ->
            assertArrayEquals(value, root.resolve(path).readBytes())
        }
        assertTrue(zip.isFile)
    }

    private fun interrupt() {
        ArchiveFixtures.writeZip(zip, mapOf("one" to byteArrayOf(1), "two" to ByteArray(150000)))
        assertThrows(Killed::class.java) { extract { name, n -> if (name == "two" && n > 1) throw Killed() } }
    }

    @Test fun `同尺寸同修改时间的用户改动也禁止续写`() {
        interrupt()
        val file = root.resolve("one")
        val time = file.lastModified()
        file.writeBytes(byteArrayOf(3))
        file.setLastModified(time)
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals(3, file.readBytes().single().toInt())
        assertFalse(root.resolve("two").exists())
    }

    @Test fun `恢复后可在尚未创建的新子目录继续写入`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf(
            "start" to byteArrayOf(1), "second" to byteArrayOf(2),
            "later/empty/" to byteArrayOf(), "later/inner/file" to byteArrayOf(3)
        ))
        assertThrows(Killed::class.java) {
            extract { name, _ -> if (name == "second") throw Killed() }
        }
        assertFalse(root.resolve("later").exists())
        // 用户另建的同名目录应阻止恢复，且不能产生“later (1)”。
        val conflict = root.resolve("later")
        assertTrue(conflict.mkdir())
        assertThrows(IllegalStateException::class.java) { extract() }
        // 遇到 later 之前 second 已完成并记账，再次恢复时应跳过这两个文件。
        assertArrayEquals(byteArrayOf(2), root.resolve("second").readBytes())
        assertTrue(conflict.list()!!.isEmpty())
        assertFalse(root.resolve("later (1)").exists())
        assertTrue(conflict.delete())
        assertEquals(2, extract().resumed)
        assertTrue(root.resolve("later/empty").isDirectory)
        assertArrayEquals(byteArrayOf(3), root.resolve("later/inner/file").readBytes())
    }

    @Test fun `换包或临时文件被修改时不得覆盖`() {
        interrupt()
        val part = File(log.read()!!.pending!!.uri)
        part.writeText("edited")
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals("edited", part.readText())
        assertTrue(incomplete.isEmpty())
        ArchiveFixtures.writeZip(zip, mapOf("other" to byteArrayOf(9)))
        assertThrows(IllegalStateException::class.java) { extract() }
        assertFalse(root.resolve("other").exists())
    }

    @Test fun `续解时取消仅在核实原有前缀后登记临时文件`() {
        interrupt()
        val part = File(log.read()!!.pending!!.uri)
        val previous = part.length()
        assertThrows(CancellationException::class.java) {
            extract { _, done -> if (done > previous + 1) throw CancellationException() }
        }
        assertEquals(listOf(part.path), incomplete)
        assertTrue(part.exists())
    }

    @Test fun `重命名和记账之间被杀可校验恢复`() {
        ArchiveFixtures.writeZip(zip, mapOf("one" to byteArrayOf(3)))
        crashAfterRename = true
        assertThrows(Killed::class.java) { extract() }
        created.clear()
        extract()
        assertTrue(created.isEmpty())
        assertNull(log.read()!!.pending)
        assertEquals("one", log.read()!!.records.single().path)
    }

    @Test fun `取消不会留下本次未完成文件或覆盖同名目录`() {
        root.mkdir()
        val old = root.resolve("one").apply { writeText("old") }
        ArchiveFixtures.writeZip(zip, mapOf("one" to byteArrayOf(5)))
        assertThrows(CancellationException::class.java) {
            extract { _, n -> if (n > 0) throw CancellationException() }
        }
        assertEquals("old", old.readText())
        assertTrue(File(tmp.root, "game (1)").list()!!.isEmpty())
    }
}
