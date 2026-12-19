package com.rommel.translator.archive

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

class SourceAccessTest {
    @get:Rule val temp = TemporaryFolder()
    private val ledgerFile get() = File(temp.root, "consumed.bin")
    private val root = "content://docs/tree/games/document/result"
    private val location = OutputLocation("games", "游戏 (2)")
    private val apk = document("apk", "app.apk")
    private val original = document("archive", "游戏.7z")
    private val nested = document("inner", "资料.zip")
    private val note = document("text", "说明.txt")
    private val files = mutableMapOf<String, TrackedFile>()
    private val attempts = mutableListOf<String>()

    private fun document(id: String, name: String) =
        TrackedFile("content://docs/tree/games/document/$id", name, 320L, 1234L)

    // 用不同的树打开同一文档。所有删除和放回都作用于同一个提供方条目。
    private fun TrackedFile.alias() = copy(uri = uri.replace("/tree/games/", "/tree/downloads/"))
    private fun key(uri: String) =
        uri.substringAfter("content://").substringBefore('/') + '\u0000' + uri.substringAfter("/document/")
    private fun put(vararg values: TrackedFile) = values.forEach { files[key(it.uri)] = it }
    private fun snapshot(uri: String) = files[key(uri)]?.copy(uri = uri)
    private fun delete(uri: String): Boolean {
        attempts.add(uri)
        return files.remove(key(uri)) != null
    }

    private fun generation() = requireNotNull(SourceLedger(ledgerFile).generation())
    private fun access(at: Long) = SourceAccess(SourceLedger(ledgerFile), at, ::key)
    private fun quick(group: List<TrackedFile>, at: Long) = SourceCleanup.remove(
        group, group.size, true, true, snapshot = ::snapshot, canDelete = { true },
        access = access(at), delete = ::delete
    )

    private fun record(outputs: List<TrackedFile>, sources: List<TrackedFile>): File {
        val file = ManualPlan.newFile(temp.newFolder())
        DataOutputStream(file.outputStream().buffered()).use { out ->
            val writer = InstallCleanupPlan.Writer(out, generation = generation())
            outputs.forEach(writer::add)
            writer.finish(listOf(root), sources, sources.size, location)
            out.writeUTF(location.name)
            out.writeBoolean(false)
        }
        return file
    }

    private fun read(file: File) = file.inputStream().use { InstallCleanupPlan.readFrom(it) }
    private fun inspect(file: File) = ManualPlan.inspect(file, access = access(read(file).generation),
        rootMatches = { _, saved -> saved == location }, snapshot = ::snapshot)
    private fun clean(plan: ManualPlan, sources: Boolean = true) = plan.run(
        cleanOutput = true, cleanSource = sources, snapshot = ::snapshot, canDelete = { true },
        delete = ::delete, hasDescendant = { _, _ -> true },
        rootMatches = { _, saved -> saved == location }, deleteEmpty = { false }
    )

    private fun install(
        file: File, state: String? = null, allowSource: Boolean = true,
        deleteFile: (String) -> Boolean = ::delete
    ): CleanupResult.Done {
        val plan = read(file)
        return plan.afterInstall(apk.uri, true, true, setOf(apk.uri), snapshot = ::snapshot,
            forEachOutput = { visit -> file.inputStream().use { InstallCleanupPlan.readFrom(it, visit = visit) } },
            deleteFile = deleteFile, deleteIfEmpty = { false }, hasDescendant = { _, _ -> true },
            beginCleanup = { true }, rootMatches = { _, saved -> saved == location },
            canDeleteSource = { allowSource }, retryState = state, access = access(plan.generation)
        ) as CleanupResult.Done
    }

    @Test fun 嵌套压缩包先从外层输出清除时内层安装记录也不能重复删除() {
        put(apk, nested)
        val outer = record(listOf(nested), emptyList())
        val originalId = key(nested.uri)
        assertEquals(0L, SourceLedger(ledgerFile).generation(listOf(originalId)))
        val inner = record(listOf(apk), listOf(nested.alias()))
        assertEquals(1, clean(inspect(outer)).files)
        put(nested)
        attempts.clear()
        val result = install(inner)
        assertEquals(listOf(apk.uri), attempts)
        assertNull(result.retryState)
        assertEquals(nested, snapshot(nested.uri))
    }

    @Test fun 最后一次核对发现其他入口已删过输出时停止处理原卷() {
        put(apk, nested, original)
        val batch = record(listOf(apk, nested), listOf(original))
        val plan = read(batch)
        var changed = false
        val result = plan.afterInstall(
            apk.uri, true, true, setOf(apk.uri), ::snapshot,
            forEachOutput = { visit -> listOf(apk, nested).forEach(visit) },
            deleteFile = ::delete, deleteIfEmpty = { false },
            hasDescendant = { _, uri ->
                if (!changed && uri == nested.uri) {
                    changed = true
                    assertEquals(1, quick(listOf(nested.alias()), plan.generation).deleted)
                    put(nested)
                }
                true
            },
            beginCleanup = { true }, rootMatches = { _, _ -> true }, access = access(plan.generation)
        ) as CleanupResult.Done
        assertEquals(listOf(apk.uri, nested.alias().uri), attempts)
        assertNull(result.retryState)
        assertEquals(original, snapshot(original.uri))
        assertEquals(nested, snapshot(nested.uri))
    }

    @Test fun 首页删过后再次放回的同名原包不会被安装后清理删除() {
        put(apk, original)
        val batch = record(listOf(apk), listOf(original))
        val quick = requireNotNull(SourceCleanup.quickDeletePlan(
            listOf(original), 1, complete = true, verified = true, deleted = 0, access = access(generation())
        ))
        val cleanup = SourceCleanup.remove(quick.sources, 1, true, true, ::snapshot,
            canDelete = { true }, access = quick.access, delete = ::delete)
        assertEquals(1, cleanup.deleted)
        put(original.copy())
        attempts.clear()
        val result = install(batch)
        assertEquals(listOf(apk.uri), attempts)
        assertEquals(1, result.kept)
        assertNull(result.retryState)
        assertEquals(original, snapshot(original.uri))
    }

    @Test fun 快捷删除后放回原包再重试安装清理不会重复删除或产生假重试() {
        put(apk, original)
        val at = generation()
        val batch = record(listOf(apk), listOf(original))
        val first = install(batch, allowSource = false)
        assertEquals(listOf(apk.uri), attempts)
        val state = requireNotNull(first.retryState)
        assertEquals(1, quick(listOf(original.alias()), at).deleted)
        put(original)
        attempts.clear()
        val retry = install(batch, state)
        assertTrue(attempts.isEmpty())
        assertEquals(0, retry.deleted)
        assertNull(retry.retryState)
        assertEquals(original, snapshot(original.uri))
    }

    @Test fun 已实际删除但提供方返回失败时不能重试同一文档或复用旧快捷删除计划() {
        put(apk, original)
        val at = generation()
        val batch = record(listOf(apk), listOf(original))
        val result = install(batch) { uri -> delete(uri) && uri != original.uri }
        assertEquals(listOf(apk.uri, original.uri), attempts)
        assertNull(result.retryState)
        put(original)
        attempts.clear()
        assertEquals(0, quick(listOf(original.alias()), at).deleted)
        assertTrue(attempts.isEmpty())
        assertEquals(original, snapshot(original.uri))
    }

    @Test fun 快捷删除预检期间另一入口已删除并放回时必须在调用删除前再次拦截() {
        put(original)
        val at = generation()
        val other = inspect(record(emptyList(), listOf(original.alias())))
        var switched = false
        val result = SourceCleanup.remove(listOf(original), 1, true, true, ::snapshot, canDelete = {
            if (!switched) {
                switched = true
                assertEquals(1, clean(other).files)
                put(original)
            }
            true
        }, access = access(at), delete = ::delete)
        assertEquals(0, result.deleted)
        assertEquals(listOf(original.alias().uri), attempts)
        assertEquals(original, snapshot(original.uri))
    }

    @Test fun 两个旧批次共享原包时已扫描的选择与重新扫描均不能重复删除() {
        put(note, original)
        val first = record(emptyList(), listOf(original.alias()))
        val second = record(listOf(note), listOf(original))
        val third = record(emptyList(), listOf(original))
        val selected = inspect(second)
        assertEquals(1, selected.source.count)
        assertEquals(1, clean(inspect(first)).files)
        put(original)
        attempts.clear()
        assertEquals(0, inspect(third).source.count)
        assertEquals(1, clean(selected).files)
        assertEquals(listOf(note.uri), attempts)
        assertEquals(original, snapshot(original.uri))
    }

    @Test fun 手动清理重写保留旧代次而重新解压生成的新清单可以删除放回的原包() {
        put(note, original)
        val old = record(listOf(note), listOf(original))
        assertEquals(2, DataInputStream(old.inputStream()).use { it.readInt() })
        val selected = inspect(old)
        assertEquals(1, quick(listOf(original.alias()), 0L).deleted)
        put(original)
        assertEquals(1, clean(selected, sources = false).files)
        val rewritten = old.parentFile!!.listFiles()!!.single()
        assertEquals(0L, read(rewritten).generation)
        assertEquals(0, inspect(rewritten).source.count)

        val fresh = record(emptyList(), listOf(original))
        assertEquals(3, DataInputStream(fresh.inputStream()).use { it.readInt() })
        val plan = read(fresh)
        assertTrue(plan.generation > 0)
        assertEquals(generation(), plan.generation)
        assertEquals(location, plan.location)
        assertEquals(1, clean(inspect(fresh)).files)
        assertNull(snapshot(original.uri))
    }

    @Test fun 正代次清单只清理部分内容后继续按登记时的代次核对() {
        put(original, nested, note)
        assertEquals(1, quick(listOf(original), generation()).deleted)
        val expected = generation()
        val old = record(listOf(note), listOf(nested))
        val selected = inspect(old)
        assertEquals(1, quick(listOf(nested.alias()), expected).deleted)
        put(nested)
        assertEquals(1, clean(selected, sources = false).files)
        val rewritten = old.parentFile!!.listFiles()!!.single()
        assertEquals(expected, read(rewritten).generation)
        assertEquals(location, read(rewritten).location)
        assertEquals(0, inspect(rewritten).source.count)
    }

    @Test fun 嵌套包被当作原卷删除后旧手动输出不能删除放回的同一文档() {
        put(nested, note)
        val batch = record(listOf(nested, note), emptyList())
        val selected = inspect(batch)
        assertEquals(2, selected.output.count)
        assertEquals(1, quick(listOf(nested.alias()), generation()).deleted)
        put(nested)
        attempts.clear()
        assertEquals(listOf(note.name), inspect(batch).output.names)
        assertEquals(1, clean(selected).files)
        assertEquals(listOf(note.uri), attempts)
        assertEquals(nested, snapshot(nested.uri))
    }

    @Test fun 嵌套包被当作原卷删除后旧安装清理只能处理仍有效的输出() {
        put(apk, nested, original)
        val batch = record(listOf(apk, nested), listOf(original))
        assertEquals(1, quick(listOf(nested.alias()), generation()).deleted)
        put(nested)
        attempts.clear()
        val result = install(batch)
        assertEquals(listOf(apk.uri), attempts)
        assertEquals(nested, snapshot(nested.uri))
        assertEquals(original, snapshot(original.uri))
        assertNull(result.retryState)
    }

    @Test fun 另一清理入口已处理第二卷时旧清单不能删除第一卷或跳到第三卷() {
        val parts = (1..3).map { document("part$it", "游戏.7z.00$it") }
        put(*parts.toTypedArray(), apk)
        val at = generation()
        val batch = record(listOf(apk), parts)
        assertEquals(1, quick(listOf(parts[1].alias()), at).deleted)
        put(parts[1])
        attempts.clear()
        assertEquals(0, quick(parts, at).deleted)
        assertTrue(attempts.isEmpty())
        val result = install(batch)
        assertEquals(listOf(apk.uri), attempts)
        assertNull(result.retryState)
        for (part in parts) assertEquals(part, snapshot(part.uri))
    }

    @Test fun 安装旧位图中首卷已删时只按原顺序重试连续尾段() {
        val parts = (1..3).map { document("part$it", "游戏.7z.00$it") }
        put(*parts.toTypedArray())
        val batch = record(listOf(apk), parts)
        assertEquals(1, quick(listOf(parts.first().alias()), generation()).deleted)
        put(parts.first())
        attempts.clear()
        // 旧位图 0x23 的第 0、1、5 位依次表示已核对 APK、首卷已处理、APK 已处理。
        val result = install(batch, state = "Iw==")
        assertEquals(listOf(parts[1].uri, parts[2].uri), attempts)
        assertEquals(2, result.deleted)
        assertNull(result.retryState)
        assertEquals(parts.first(), snapshot(parts.first().uri))
    }

    @Test fun 首次预检发现末卷缺少稳定标识或同一文档重复出现时整组都不能删除() {
        put(original, nested)
        val ledger = SourceLedger(ledgerFile)
        val access = SourceAccess(ledger, generation()) { uri -> if (uri == nested.uri) null else key(uri) }
        for (group in listOf(listOf(original, nested), listOf(original, original.alias()))) {
            val result = SourceCleanup.remove(group, 2, true, true, ::snapshot,
                canDelete = { true }, access = access, delete = ::delete)
            assertEquals(0, result.deleted)
            assertTrue(attempts.isEmpty())
        }
        assertEquals(0L, generation())
    }
}
