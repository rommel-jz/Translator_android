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
    private var failOnConcurrentAccess = false
    private var readers = 0
    private var writes = 0
    private var beforePublish: (File) -> Unit = {}
    private var renameCalls = 0
    private var missingQueryError: RuntimeException? = null
    private var attemptedCollision = false
    private var raceOnCreate: String? = null
    private val recorded = mutableListOf<TrackedFile>()
    private val incomplete = mutableListOf<String>()
    private class Killed : Error()

    private val target = object : ZipDestination {
        override fun newTitle() = availableName(tmp.root.list()!!.toSet(), "game", true)
        override fun root(title: String) = File(tmp.root, title).path
        override fun child(parent: String, name: String) = File(parent, name).path
        override fun childNames(parent: String) = File(parent).list()!!.toSet()
        override fun exists(uri: String): Boolean {
            if (File(uri).exists()) return true
            missingQueryError?.let { throw it }
            return false
        }
        override fun isDirectory(uri: String): Boolean {
            // Android 14 的 SAF 在查询不存在的目标 URI 时可能直接拒绝访问。
            if (!File(uri).exists()) throw SecurityException("无法确认不存在的文档属于目录树")
            return File(uri).isDirectory
        }
        override fun create(uri: String, directory: Boolean): String {
            if (directory && uri == raceOnCreate) {
                File(uri).writeText("user")
                val actual = File("$uri (1)")
                check(actual.mkdir())
                return actual.path
            }
            if (File(uri).exists()) attemptedCollision = true
            check(if (directory) File(uri).mkdir() else File(uri).createNewFile())
            created += uri
            return uri
        }
        override fun snapshot(uri: String) = File(uri).takeIf { it.isFile }?.let {
            TrackedFile(uri, it.name, it.length(), it.lastModified())
        }
        override fun input(uri: String): java.io.InputStream {
            readers++
            return object : java.io.FilterInputStream(File(uri).inputStream()) {
                private var closed = false
                override fun close() {
                    if (!closed) readers--
                    closed = true
                    super.close()
                }
            }
        }
        override fun output(uri: String): FileOutputStream {
            check(!failOnConcurrentAccess || readers == 0) { "同一文档仍在读取中" }
            writes++
            if (File(uri).length() > 0L && File(uri).length() % 4096L != 0L) {
                val gap = (4096L - File(uri).length() % 4096L).toInt()
                // 模拟 Android 14 上复现的故障：向旧临时文件追加时，页尾读回全零。
                return object : FileOutputStream(uri, true) {
                    var remaining = gap
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val n = minOf(remaining, len)
                        super.write(ByteArray(n), 0, n)
                        remaining -= n
                        super.write(b, off + n, len - n)
                    }
                }
            }
            return FileOutputStream(uri, true)
        }
        override fun publish(temp: String, dest: String): String {
            renameCalls++
            beforePublish(File(temp))
            val name = if (File(dest).exists()) File("$dest (1)") else File(dest)
            check(File(temp).renameTo(name))
            if (crashAfterRename) throw Killed()
            return name.path
        }
        override fun discard(uri: String) = File(uri).delete()
        override fun checkSpace(remaining: Long) { check(remaining <= space) }
    }

    private fun extract(progress: (String, Long) -> Unit = { _, _ -> }) = zip.inputStream().use { stream ->
        val source = requireNotNull(DirectZip.open(stream.channel) {})
        ZipPublisher(source, target, log).run(
            "source", onFile = { recorded += it }, onIncomplete = { incomplete += it },
            onProgress = { name, done, _ -> progress(name, done) }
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
        assertEquals(31, created.count { it.endsWith(".part") })
        assertTrue(root.resolve("empty").isDirectory)
        assertEquals(100, root.walk().count { it.isFile })
        assertFalse(File(tmp.root, "game (1)").exists())
        entries.filterKeys { !it.endsWith('/') }.forEach { (path, value) ->
            assertArrayEquals(value, root.resolve(path).readBytes())
        }
        assertTrue(zip.isFile)
    }

    @Test fun `强停在非整页边界时重写本项防止页尾被清零`() {
        val data = ByteArray(200_000) { ((it % 251) + 1).toByte() }
        ArchiveFixtures.writeZip(zip, mapOf("data" to data))
        assertThrows(Killed::class.java) { extract { _, count -> if (count > 8192) throw Killed() } }
        val part = File(log.read()!!.pending!!.uri)
        java.io.RandomAccessFile(part, "rw").use { it.setLength(7753) }
        extract()
        assertArrayEquals(data, root.resolve("data").readBytes())
        assertFalse(part.exists())
        assertEquals(2, created.count { it.endsWith(".part") })
    }

    private fun interrupt() {
        ArchiveFixtures.writeZip(zip, mapOf("one" to byteArrayOf(1), "two" to ByteArray(150000)))
        assertThrows(Killed::class.java) { extract { name, n -> if (name == "two" && n > 1) throw Killed() } }
    }

    @Test fun `大文件续解时在重写前单独报告已有临时内容的校验进度`() {
        val bytes = ByteArray(400000) { it.toByte() }
        ArchiveFixtures.writeZip(zip, mapOf("large" to bytes))
        assertThrows(Killed::class.java) { extract { _, count -> if (count >= 200000) throw Killed() } }
        val length = File(log.read()!!.pending!!.uri).length()
        var checked = -1L
        var samples = 0
        zip.inputStream().use { stream ->
            val source = requireNotNull(DirectZip.open(stream.channel) {})
            ZipPublisher(source, target, log).run(
                "source", onCheckPartial = { name, count, total ->
                    assertEquals("large", name)
                    assertEquals(length, total)
                    assertTrue(count in (checked + 1)..total)
                    checked = count
                    samples++
                }
            ) { _, _, _ -> assertEquals(length, checked) }
        }
        assertTrue(samples > 2)
        assertArrayEquals(bytes, root.resolve("large").readBytes())
    }

    @Test fun `校验前缀完成且读句柄关闭后才能打开写入流`() {
        interrupt()
        failOnConcurrentAccess = true
        extract()
        assertEquals(0, readers)
        assertArrayEquals(ByteArray(150000), root.resolve("two").readBytes())
    }

    @Test fun `已经写满但没有改名的临时文件不再打开写入`() {
        ArchiveFixtures.writeZip(zip, mapOf("tiny" to byteArrayOf(7)))
        assertThrows(Killed::class.java) { extract { _, done -> if (done == 1L) throw Killed() } }
        writes = 0
        assertTrue(extract().continued)
        assertEquals(0, writes)
        assertArrayEquals(byteArrayOf(7), root.resolve("tiny").readBytes())
    }

    @Test fun `输出介质写坏同尺寸文件时不能成功`() {
        ArchiveFixtures.writeZip(zip, mapOf("data" to byteArrayOf(1,2,3)))
        beforePublish = { it.writeBytes(byteArrayOf(1,2,4)) }
        assertThrows(IllegalStateException::class.java) { extract() }
        assertTrue(zip.isFile)
    }

    @Test fun `写后面条目时前面文件被等长修改不能成功`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("one" to byteArrayOf(1), "two" to byteArrayOf(2)))
        assertThrows(IllegalStateException::class.java) {
            extract { name, done ->
                if (name == "two" && done == 2L) {
                    val old = root.resolve("one")
                    val time = old.lastModified()
                    old.writeBytes(byteArrayOf(8))
                    old.setLastModified(time)
                }
            }
        }
        assertArrayEquals(byteArrayOf(8), root.resolve("one").readBytes())
        assertFalse(recorded.any { it.name == "one" })
    }

    @Test fun `写入后续条目时已完成文件被移走应提示变化且不再登记`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("one" to byteArrayOf(1), "two" to byteArrayOf(2)))
        val error = assertThrows(ZipOutputChanged::class.java) {
            extract { name, n -> if (name == "two" && n == 2L) assertTrue(root.resolve("one").delete()) }
        }
        assertEquals("one", error.path)
        assertFalse(recorded.any { it.name == "one" })
        assertTrue(zip.isFile)
    }

    @Test fun `核对最后一个大文件期间先前文件被移走时必须保留原包`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("one" to byteArrayOf(1), "two" to ByteArray(100000)))
        zip.inputStream().use { stream ->
            val source = requireNotNull(DirectZip.open(stream.channel) {})
            assertThrows(ZipOutputChanged::class.java) {
                ZipPublisher(source, target, log).run(
                    "source", onVerify = { name, _, _, restoring ->
                        if (!restoring && name == "two") root.resolve("one").delete()
                    }
                ) { _, _, _ -> }
            }
        }
        assertTrue(zip.isFile)
    }

    @Test fun `Android本地提供方拒绝查询尚不存在的子文档时可以续解`() {
        interrupt()
        missingQueryError = IllegalArgumentException("Failed to determine if two is child of game: java.io.FileNotFoundException: Missing file")
        assertEquals(1, extract().resumed)
        assertArrayEquals(ByteArray(150000), root.resolve("two").readBytes())
    }

    @Test fun `空目录在写入期间被移动也不能判定整包完成`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("empty/" to byteArrayOf(), "next" to byteArrayOf(1)))
        assertThrows(IllegalStateException::class.java) {
            extract { _, n -> if (n == 1L) assertTrue(root.resolve("empty").delete()) }
        }
    }

    @Test fun `同尺寸同修改时间的用户改动也禁止续写`() {
        interrupt()
        val part = File(log.read()!!.pending!!.uri)
        val file = root.resolve("one")
        val time = file.lastModified()
        file.writeBytes(byteArrayOf(3))
        file.setLastModified(time)
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals(3, file.readBytes().single().toInt())
        assertFalse(root.resolve("two").exists())
        assertEquals(listOf(part.path), incomplete)
        assertTrue(part.isFile)
    }

    @Test fun `用户放入同名文件时只登记经校验的临时文件`() {
        interrupt()
        val part = File(log.read()!!.pending!!.uri)
        val mine = root.resolve("two").apply { writeText("user") }
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals("user", mine.readText())
        assertEquals(listOf(part.path), incomplete)
        incomplete.clear()
        part.writeText("unrelated")
        assertThrows(IllegalStateException::class.java) { extract() }
        assertTrue(incomplete.isEmpty())
        assertEquals("unrelated", part.readText())
    }

    @Test fun `暂停期间新建同名文件不能让系统额外生成副本`() {
        ArchiveFixtures.writeZip(zip, mapOf("file" to byteArrayOf(7)))
        assertThrows(IllegalStateException::class.java) {
            extract { _, n -> if (n > 0) root.resolve("file").writeText("mine") }
        }
        assertEquals(0, renameCalls)
        assertEquals("mine", root.resolve("file").readText())
        assertEquals(listOf("file"), root.list()!!.toList())
    }

    @Test fun `解压首个文件时新建后续同名目录不能触发系统自动编号`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("one" to byteArrayOf(1), "later/child" to byteArrayOf(2)))
        val mine = root.resolve("later")
        assertThrows(ZipOutputChanged::class.java) {
            extract { name, n -> if (name == "one" && n > 0) assertTrue(mine.mkdir()) }
        }
        assertFalse(attemptedCollision)
        assertTrue(mine.list()!!.isEmpty())
        assertTrue(zip.isFile)
    }

    @Test fun `系统在创建目录时另取名称应登记实际目录且不得继续写入`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("later/child" to byteArrayOf(2)))
        val mine = root.resolve("later")
        raceOnCreate = mine.path
        val logged = mutableListOf<String>()
        zip.inputStream().use { stream ->
            val source = requireNotNull(DirectZip.open(stream.channel) {})
            assertThrows(ZipOutputChanged::class.java) {
                ZipPublisher(source, target, log).run(
                    "source", onDirectory = { _, uri -> logged += uri }
                ) { _, _, _ -> }
            }
        }
        assertEquals(listOf(root.path, root.resolve("later (1)").path), logged)
        assertEquals(0, writes)
        assertEquals("user", mine.readText())
    }

    @Test fun `已有同名大文件时应在创建临时文件之前停止`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("one" to byteArrayOf(1), "later" to ByteArray(200000)))
        val mine = root.resolve("later")
        assertThrows(ZipOutputChanged::class.java) {
            extract { name, n -> if (name == "one" && n > 0) mine.writeText("mine") }
        }
        assertEquals(1, writes)
        assertEquals("mine", mine.readText())
    }

    @Test fun `续解期间新增目录时不得使用过期的子项列表`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf(
            "one" to byteArrayOf(1), "a/child" to byteArrayOf(2), "b/child" to byteArrayOf(3)
        ))
        assertThrows(Killed::class.java) { extract { _, n -> if (n > 0) throw Killed() } }
        assertThrows(ZipOutputChanged::class.java) {
            extract { name, n -> if (name == "a/child" && n == 2L) root.resolve("b").writeText("user") }
        }
        assertFalse(attemptedCollision)
        assertEquals("user", root.resolve("b").readText())
    }

    @Test fun `未完成文件变为目录时不能当作缺失文件续解并清理原包`() {
        interrupt()
        val temp = File(log.read()!!.pending!!.uri)
        assertTrue(temp.delete())
        assertTrue(temp.mkdir())
        val mine = temp.resolve("mine").apply { writeText("new") }
        writes = 0
        assertThrows(ZipOutputChanged::class.java) { extract() }
        assertEquals(0, writes)
        assertTrue(incomplete.isEmpty())
        assertEquals("new", mine.readText())
        assertTrue(zip.isFile)
    }

    @Test fun `确实缺失的临时文件可从该条目开头恢复`() {
        interrupt()
        assertTrue(File(log.read()!!.pending!!.uri).delete())
        missingQueryError = IllegalArgumentException("java.io.FileNotFoundException: Missing file")
        assertEquals(1, extract().resumed)
        assertArrayEquals(ByteArray(150000), root.resolve("two").readBytes())
    }

    @Test fun `提供方恰好在改名时发生冲突也能登记副本供手动清理`() {
        ArchiveFixtures.writeZip(zip, mapOf("file" to byteArrayOf(7)))
        beforePublish = { root.resolve("file").writeText("mine") }
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals("mine", root.resolve("file").readText())
        assertEquals(listOf(root.resolve("file (1)").path), incomplete)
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
        writes = 0
        assertThrows(IllegalStateException::class.java) { extract() }
        assertEquals(0, writes)
        assertEquals("edited", part.readText())
        assertTrue(incomplete.isEmpty())
        ArchiveFixtures.writeZip(zip, mapOf("other" to byteArrayOf(9)))
        assertThrows(IllegalStateException::class.java) { extract() }
        assertFalse(root.resolve("other").exists())
    }

    @Test fun `续解时取消清理已核实的临时文件和本次新文件`() {
        interrupt()
        val part = File(log.read()!!.pending!!.uri)
        val previous = part.length()
        assertThrows(CancellationException::class.java) {
            extract { _, done -> if (done > previous + 1) throw CancellationException() }
        }
        assertTrue(incomplete.isEmpty())
        assertFalse(part.exists())
        assertTrue(root.list()!!.none { it.endsWith(".part") })
    }

    @Test fun `取消时临时文件已被等长替换则不得误删或登记`() {
        ArchiveFixtures.writeZip(zip, mapOf("one" to ByteArray(19)))
        assertThrows(CancellationException::class.java) {
            extract { _, count ->
                if (count == 19L) {
                    File(created.last()).writeBytes(ByteArray(19) { 7 })
                    throw CancellationException()
                }
            }
        }
        assertArrayEquals(ByteArray(19) { 7 }, File(created.last()).readBytes())
        assertTrue(incomplete.isEmpty())
    }

    @Test fun `续解时首项已移走仍要登记核实过的临时文件及其父目录`() {
        ArchiveFixtures.writeZip(zip, linkedMapOf("first" to byteArrayOf(1), "work/sub/large" to ByteArray(200000)))
        assertThrows(Killed::class.java) {
            extract { name, done -> if (name == "work/sub/large" && done > 1) throw Killed() }
        }
        val part = File(log.read()!!.pending!!.uri)
        assertTrue(root.resolve("first").renameTo(tmp.root.resolve("moved")))
        val dirs = mutableListOf<String>()
        zip.inputStream().use { stream ->
            val source = requireNotNull(DirectZip.open(stream.channel) {})
            assertThrows(ZipOutputChanged::class.java) {
                ZipPublisher(source, target, log).run(
                    "source", onDirectory = { _, uri -> dirs += uri }, onIncomplete = { incomplete += it }
                ) { _, _, _ -> }
            }
        }
        assertEquals(listOf(part.path), incomplete)
        assertEquals(listOf(root.path, root.resolve("work").path, root.resolve("work/sub").path), dirs)
        assertTrue(part.isFile)
        assertTrue(tmp.root.resolve("moved").isFile)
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
