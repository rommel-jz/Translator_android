package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

class StagedOutputCheckTest {
    @get:Rule val temp = TemporaryFolder()

    /** 模拟 SAF 的两种独立观察结果。文件内容可变化，文档 ID 和时间戳可能不变。 */
    private class Documents {
        val contents = mutableMapOf<String, ByteArray>()
        val metadata = mutableMapOf<String, TrackedFile?>()
        val opened = mutableListOf<String>()
        val verified = mutableListOf<TrackedFile>()
        var beforeOpen: (String) -> Unit = {}
        private var count = 0
        private var total = 0L

        fun write(log: StagedOutputCheck, uri: String, text: String, modified: Long? = 10L) {
            val data = text.toByteArray()
            val bytes = data.size.toLong()
            contents[uri] = data
            metadata[uri] = modified?.let { TrackedFile(uri, uri.substringAfterLast('/'), bytes, it) }
            log.record(uri, bytes, CRC32().apply { update(data) }.value, metadata[uri])
            count++
            total += bytes
        }

        fun open(uri: String): InputStream {
            opened += uri
            beforeOpen(uri)
            return contents.getValue(uri).inputStream()
        }

        fun verify(log: StagedOutputCheck, onVerified: (TrackedFile) -> Unit = { verified += it }): Boolean =
            log.verify(count, total, metadata::get, ::open, onVerified = onVerified)
    }

    @Test fun `先写完再读回 每个文件包括空文件只打开一次 核对结果可写入原清理日志`() {
        val docs = Documents()
        val work = temp.newFolder()
        val saved = mutableListOf<TrackedFile>()
        OutputJournal(work) { pending, incomplete ->
            assertFalse(incomplete)
            pending.inputStream().buffered().use { input ->
                InstallCleanupPlan.readFrom(input) { saved += it }
            }
            true
        }.use { cleanup ->
            cleanup.directory("结果", "out")
            StagedOutputCheck(work).use { log ->
                docs.write(log, "out/a", "你好")
                docs.write(log, "out/b", "")
                assertTrue(docs.opened.isEmpty())
                assertTrue(docs.verify(log, cleanup::add))
            }
            assertTrue(cleanup.register(emptyList(), 0))
        }
        assertEquals(listOf("out/a", "out/b"), docs.opened)
        assertEquals(listOf("out/a", "out/b"), saved.map { it.uri })
    }

    @Test fun `目标报告大小和时间不变 读回缺字节多字节或等长换内容均不能通过`() {
        for (replacement in listOf("ab", "abcd", "xyz")) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "out/a", "abc")
                docs.write(log, "out/b", "later")
                docs.contents["out/a"] = replacement.toByteArray()
                assertThrows(IllegalStateException::class.java) { docs.verify(log) }
                assertTrue("out/a" in docs.opened)
                assertTrue(docs.verified.none { it.uri == "out/a" })
            }
        }
    }

    @Test fun `读回后一个文件时前一个被移动或改写 必须在最后整批复核时发现`() {
        for (missing in listOf(false, true)) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "out/a", "first")
                docs.write(log, "out/b", "later")
                docs.beforeOpen = { uri ->
                    if (uri == "out/b") {
                        docs.metadata["out/a"] = if (missing) null else docs.metadata["out/a"]!!.copy(modified = 11)
                        if (!missing) docs.contents["out/a"] = "other".toByteArray()
                    }
                }
                assertThrows(IllegalStateException::class.java) { docs.verify(log) }
                val opened = listOf("out/a", "out/b")
                assertEquals(if (missing) opened else opened + "out/a", docs.opened)
                assertTrue(docs.verified.none { it.uri == "out/a" })
            }
        }
    }

    @Test fun `仅修改时间延迟更新时再次核对内容 禁止使用新快照登记和删除原包`() {
        val docs = Documents()
        StagedOutputCheck(temp.newFolder()).use { log ->
            docs.write(log, "out/a", "first")
            docs.write(log, "out/b", "later")
            docs.beforeOpen = { uri ->
                if (uri == "out/b") docs.metadata["out/a"] = docs.metadata["out/a"]!!.copy(modified = 11)
            }
            assertFalse(docs.verify(log))
            assertEquals(listOf("out/a", "out/b", "out/a"), docs.opened)
            assertTrue(docs.verified.none { it.uri == "out/a" })
        }
    }

    @Test fun `修改时间再次变化时不可采用第二次读回的结果`() {
        val docs = Documents()
        StagedOutputCheck(temp.newFolder()).use { log ->
            docs.write(log, "out/a", "first")
            docs.beforeOpen = {
                val previous = docs.metadata.getValue(it)!!
                docs.metadata[it] = previous.copy(modified = previous.modified + 1)
            }
            assertThrows(IllegalStateException::class.java) { docs.verify(log) }
            assertTrue(docs.verified.isEmpty())
        }
    }

    @Test fun `收尾查询短暂不可用时 只有再次回读和复查均一致才可登记`() {
        for (mode in listOf("missing", "size", "time", "changed", "moved")) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "a", "abc")
                var calls = 0
                val original = docs.metadata["a"]!!
                fun query(uri: String): TrackedFile? {
                    calls++
                    if (calls == 1) return when (mode) {
                        "size" -> original.copy(size = -1)
                        "time" -> original.copy(modified = 0)
                        else -> null
                    }
                    if (calls == 2 && mode == "changed") docs.contents[uri] = "xyz".toByteArray()
                    if (calls == 3 && mode == "moved") return null
                    return original
                }
                val progress = mutableListOf<Long>()
                fun checkAll() = log.verify(1, 3L, ::query, docs::open,
                    onVerified = { docs.verified += it }, onBytes = { done, _ -> progress += done })
                if (mode == "changed" || mode == "moved") {
                    assertThrows(IllegalStateException::class.java) { checkAll() }
                    assertTrue(docs.verified.isEmpty())
                } else {
                    assertTrue(checkAll())
                    assertEquals(listOf(original), docs.verified)
                }
                assertEquals(listOf("a", "a"), docs.opened)
                assertEquals(listOf(0L, 3L), progress)
            }
        }
    }

    @Test fun `已确认的改名或长度改变不重试 不允许再次出现的同名文件参与清理`() {
        for (rename in listOf(true, false)) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "a", "abc")
                var calls = 0
                val entry = docs.metadata["a"]!!
                assertThrows(IllegalStateException::class.java) {
                    log.verify(1, 3, {
                        if (++calls > 1) entry else if (rename) entry.copy(name = "b") else entry.copy(size = 4)
                    }, docs::open, onVerified = { fail("不应登记") })
                }
                assertEquals(1, calls)
            }
        }
    }

    @Test fun `提供方打开消失的路径时抛参数异常 只提示文件名并保留原包`() {
        val docs = Documents()
        StagedOutputCheck(temp.newFolder()).use { log ->
            docs.write(log, "out/a.txt", "abc")
            docs.beforeOpen = { throw IllegalArgumentException("Missing file for primary:private/path") }
            val error = assertThrows(IllegalStateException::class.java) { docs.verify(log) }
            assertTrue(error.message.orEmpty().contains("已保留原包"))
            assertTrue(error.message.orEmpty().contains("a.txt"))
            assertFalse(error.message.orEmpty().contains("private/path"))
            assertTrue(docs.verified.isEmpty())
        }
    }

    @Test fun `核对目录时先写入的文件被移动 必须在提交清理前发现`() {
        val docs = Documents()
        StagedOutputCheck(temp.newFolder()).use { log ->
            docs.write(log, "out/a", "abc")
            assertThrows(IllegalStateException::class.java) {
                log.verify(1, 3, docs.metadata::get, docs::open, beforeMetadata = {
                    assertEquals(listOf("out/a"), docs.opened)
                    docs.metadata.remove("out/a")
                }, onVerified = { docs.verified += it })
            }
            assertTrue(docs.verified.isEmpty())
        }
    }

    @Test fun `写完时缺失快照或修改时间仍须回读 原包不能删除`() {
        val source = TrackedFile("src", "game.7z", 123, 42)
        for (modified in listOf(null, 0L)) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "out/a", "abc", modified)
                docs.write(log, "out/b", "def")
                val verified = docs.verify(log)
                assertFalse(verified)
                assertEquals(listOf("out/a", "out/b"), docs.opened)
                assertTrue(docs.verified.none { it.uri == "out/a" })
                val removed = SourceCleanup.remove(listOf(source), 1, true, verified,
                    snapshot = { source }, canDelete = { true }, delete = { error("不得删除原包") })
                assertEquals(0, removed.deleted)
                assertNull(SourceCleanup.quickDeletePlan(listOf(source), 1, true, verified, 0))
            }
        }
    }

    @Test fun `读回中取消会关闭句柄和临时日志 不登记尚未核对的文件`() {
        val work = temp.newFolder()
        val data = ByteArray(512 * 1024) { it.toByte() }
        val output = TrackedFile("out/a", "a", data.size.toLong(), 10)
        var closed = false
        var checked = 0L
        assertThrows(CancellationException::class.java) {
            StagedOutputCheck(work).use { log ->
                log.record(output.uri, output.size, CRC32().apply { update(data) }.value, output)
                log.verify(1, output.size, { output }, {
                    object : ByteArrayInputStream(data) {
                        override fun close() { closed = true; super.close() }
                    }
                }, checkActive = { if (checked > 0) throw CancellationException("stop") },
                    onVerified = { fail("取消后不应登记") },
                    onBytes = { bytes, total -> assertEquals(output.size, total); checked = bytes })
            }
        }
        assertTrue(checked in 1L until output.size)
        assertTrue(closed)
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test fun `日志漏项或总字节数与暂存扫描不符时禁止成功`() {
        for ((count, bytes) in listOf(2 to 3L, 1 to 4L)) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "out/a", "abc")
                assertThrows(IllegalStateException::class.java) {
                    log.verify(count, bytes, docs.metadata::get, docs::open)
                }
            }
        }
    }

    @Test fun `空目录批次无文件可回读 日志只能完成一次`() {
        StagedOutputCheck(temp.newFolder()).use { log ->
            assertTrue(log.verify(0, 0L, { error("空清单") }, { error("空清单") }))
            assertThrows(IllegalStateException::class.java) { log.verify(0, 0L, { null }, { null }) }
            assertThrows(IllegalStateException::class.java) { log.record("a", 0L, 0L, null) }
        }
    }

    @Test fun `首次打不开时继续核对其他文件 但不允许整批登记或清理`() {
        for (failure in listOf(null, IOException("无法打开"), SecurityException("无读取权限"))) {
            val docs = Documents()
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "a", "123456789") // CRC32 高位为 1
                docs.write(log, "b", "x")
                docs.write(log, "c", "y")
                val verified = log.verify(3, 11L, docs.metadata::get, { uri ->
                    if (uri != "b") docs.open(uri)
                    else if (failure != null) throw failure else null
                }, onVerified = { fail("不可登记未完整核对的批次") })
                assertFalse(verified)
                assertEquals(listOf("a", "c"), docs.opened)
            }
        }
    }

    @Test fun `首次打开时取消不能被视为读取权限不足`() {
        val docs = Documents()
        StagedOutputCheck(temp.newFolder()).use { log ->
            docs.write(log, "a", "x")
            assertThrows(CancellationException::class.java) {
                log.verify(1, 1L, docs.metadata::get, { throw CancellationException("stop") })
            }
        }
    }

    @Test fun `打开后的读取或关闭异常必须传播 零进展应立即失败`() {
        for (mode in listOf("read", "close", "zero")) {
            val docs = Documents()
            val stream = object : ByteArrayInputStream(byteArrayOf(120)) {
                var calls = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (mode == "read") throw IOException("read")
                    if (mode == "zero") {
                        assertEquals(1, ++calls)
                        return 0
                    }
                    return super.read(b, off, len)
                }
                override fun close() {
                    if (mode == "close") throw IOException("close")
                    super.close()
                }
            }
            StagedOutputCheck(temp.newFolder()).use { log ->
                docs.write(log, "a", "x")
                val problem = assertThrows(Exception::class.java) {
                    log.verify(1, 1L, docs.metadata::get, { stream })
                }
                if (mode == "zero") assertTrue(problem is IllegalStateException)
                else {
                    assertTrue(problem is IOException)
                    assertEquals(mode, problem.message)
                }
            }
        }
    }

    @Test fun `截断改写或追加日志数据不可授权清理`() {
        for (mode in listOf("truncated", "changed", "extra")) {
            val work = temp.newFolder()
            val docs = Documents()
            var altered = false
            StagedOutputCheck(work).use { log ->
                docs.write(log, "a", "x")
                assertThrows(IllegalStateException::class.java) {
                    log.verify(1, 1L, docs.metadata::get, docs::open, checkActive = {
                        if (!altered) {
                            altered = true
                            RandomAccessFile(work.listFiles()!!.single(), "rw").use { file ->
                                val length = file.length()
                                assertTrue(length > 0)
                                when (mode) {
                                    "truncated" -> file.setLength(length - 1)
                                    "changed" -> {
                                        file.seek(length - 1)
                                        val last = file.readByte()
                                        file.seek(length - 1)
                                        file.writeByte(last.toInt() xor 1)
                                    }
                                    else -> file.setLength(length + 1)
                                }
                            }
                        }
                    }, onVerified = { fail("损坏的日志不可登记") })
                }
                assertTrue(altered)
            }
            assertTrue(work.listFiles()!!.isEmpty())
        }
    }

    @Test fun `拒绝超长 URI 以及累计长度溢出`() {
        StagedOutputCheck(temp.newFolder()).use { log ->
            assertThrows(IllegalArgumentException::class.java) { log.record("x".repeat(65_536), 0, 0, null) }
        }
        StagedOutputCheck(temp.newFolder()).use { log ->
            log.record("a", Long.MAX_VALUE, 0, null)
            assertThrows(IllegalStateException::class.java) { log.record("b", 1, 0, null) }
        }
    }

    @Test fun `五万个空文件边写边落盘 逐条核对并删除临时日志`() {
        val count = 50_000
        val work = temp.newFolder()
        val empty = ByteArray(0)
        var opened = 0
        var verified = 0
        fun snapshot(uri: String) = TrackedFile(uri, uri.substringAfterLast('/'), 0L, 100)
        StagedOutputCheck(work).use { log ->
            repeat(count) { index ->
                val uri = "out/$index"
                log.record(uri, 0L, 0L, snapshot(uri))
            }
            assertTrue(work.listFiles()!!.sumOf { it.length() } > 64 * 1024L)
            assertTrue(log.verify(count, 0L, ::snapshot, { uri ->
                assertEquals("out/$opened", uri)
                opened++
                empty.inputStream()
            }, onVerified = { verified++ }))
        }
        assertEquals(count, opened)
        assertEquals(count, verified)
        assertTrue(work.listFiles()!!.isEmpty())
    }
}
