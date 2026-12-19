package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.CRC32

/** 仅用于可核对目录关系、支持原地改名的本地存储。创建和发布都必须拒绝覆盖。 */
internal interface ZipDestination {
    fun newTitle(): String
    fun root(title: String): String
    fun child(parent: String, name: String): String
    fun childNames(parent: String): Set<String>
    fun isDirectory(uri: String): Boolean
    fun create(uri: String, directory: Boolean)
    fun snapshot(uri: String): TrackedFile?
    fun input(uri: String): InputStream
    fun append(uri: String): OutputStream
    fun publish(temp: String, dest: String)
    fun discard(uri: String): Boolean
    fun checkSpace(remaining: Long)
}

/** 旧输出必须同时匹配相对路径、文档、元数据和 ZIP 校验值。只向本次创建的临时文件追加。 */
internal class ZipPublisher(
    private val source: DirectZip,
    private val target: ZipDestination,
    private val checkpoint: ZipCheckpoint
) {
    data class Result(val title: String, val directories: List<String>, val resumed: Int)
    private val buffer = ByteArray(64 * 1024)

    fun run(
        identity: String,
        checkActive: () -> Unit = {},
        onDirectory: (String, String) -> Unit = { _, _ -> },
        onFile: (TrackedFile) -> Unit = {},
        onIncomplete: (String) -> Unit = {},
        onProgress: (String, Long, Long) -> Unit
    ): Result {
        val key = identity + ":" + source.fingerprint
        val state = checkpoint.read()
        check(state == null || state.header.identity == key) { "原包或输出位置有变化，已停止续解并保留原包" }
        val title = state?.header?.title ?: target.newTitle()
        val root = target.root(title)
        val directories = linkedMapOf("" to root)
        val finished = hashMapOf<String, TrackedFile>()
        val items = source.entries.associateBy { it.path }
        var done = 0L
        var pending = state?.pending
        checkActive()
        if (state == null) {
            target.checkSpace(source.totalSize)
            target.create(root, true)
            onDirectory(title, root)
            checkpoint.start(ZipCheckpoint.Header(key, root, title))
        } else {
            check(root == state.header.rootUri && target.isDirectory(root)) { "续解目录已移动或不可访问，已保留原包" }
            onDirectory(title, root)
        }
        for (record in state?.records.orEmpty()) {
            checkActive()
            val parent = directories[record.path.substringBeforeLast('/', "")] ?: changed(record.path)
            val uri = target.child(parent, record.path.substringAfterLast('/'))
            if (record.uri != uri) changed(record.path)
            if (record.directory) {
                if (!target.isDirectory(uri)) changed(record.path)
                directories[record.path] = uri
                onDirectory(title, uri)
            } else {
                val item = items[record.path] ?: changed(record.path)
                val file = target.snapshot(uri) ?: changed(record.path)
                if (file.modified != record.modified || file.size != record.size) changed(record.path)
                verify(file, item, checkActive)
                finished[record.path] = file
                onFile(file)
                done += file.size
            }
        }
        val resumed = finished.size
        val partialSize = pending?.let { part ->
            val item = source.entries.firstOrNull { !it.directory && it.path !in finished }
            check(item != null && item.path == part.path) { "ZIP 续解顺序不一致，已停止写入" }
            val parent = directories[part.path.substringBeforeLast('/', "")] ?: changed(part.path)
            val dest = target.child(parent, part.path.substringAfterLast('/'))
            val size = target.snapshot(part.uri)?.size ?: target.snapshot(dest)?.size ?: 0L
            if (size > item.size) changed(part.path)
            size
        } ?: 0L
        if (state != null) target.checkSpace((source.totalSize - done - partialSize).coerceAtLeast(0))

        // SAF 可能拒绝查询不存在的文档。仅枚举上次已建的父目录，并为每个父目录查询一次。
        val existingParents = if (state != null) directories.values.toHashSet() else emptySet()
        val existingNames = mutableMapOf<String, Set<String>>()
        fun ensureDirectory(path: String): String {
            directories[path]?.let { return it }
            val parent = ensureDirectory(path.substringBeforeLast('/', ""))
            val name = path.substringAfterLast('/')
            val uri = target.child(parent, name)
            checkActive()
            if (parent in existingParents && name in existingNames.getOrPut(parent) { target.childNames(parent) }) {
                changed(path)
            }
            target.create(uri, true)
            onDirectory(title, uri)
            checkpoint.complete(ZipCheckpoint.Record(path, uri, true, 0, 0))
            directories[path] = uri
            return uri
        }
        for (item in source.entries) {
            checkActive()
            if (item.directory) {
                ensureDirectory(item.path)
                continue
            }
            if (item.path in finished) continue
            val parent = ensureDirectory(item.path.substringBeforeLast('/', ""))
            onProgress(item.path, done, source.totalSize)
            val file = publishFile(item, parent, pending, checkActive, onIncomplete) { count ->
                onProgress(item.path, done + count, source.totalSize)
            }
            onFile(file)
            checkpoint.complete(ZipCheckpoint.Record(item.path, file.uri, false, file.size, file.modified))
            pending = null
            finished[item.path] = file
            done += file.size
        }
        check(done == source.totalSize && pending == null) { "ZIP 写入不完整，已保留原包" }
        for ((path, file) in finished) {
            checkActive()
            if (target.snapshot(file.uri) != file) changed(path)
        }
        return Result(title, directories.values.toList(), resumed)
    }

    private fun verify(file: TrackedFile, item: DirectZip.Item, checkActive: () -> Unit) {
        if (item.directory || file.size != item.size) changed(item.path)
        val crc = CRC32()
        var count = 0L
        target.input(file.uri).use { input ->
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > item.size) changed(item.path)
                crc.update(buffer, 0, n)
            }
        }
        if (count != item.size || crc.value != item.crc) changed(item.path)
    }

    private fun publishFile(
        item: DirectZip.Item, parent: String, pending: ZipCheckpoint.Pending?,
        checkActive: () -> Unit, onIncomplete: (String) -> Unit, progress: (Long) -> Unit
    ): TrackedFile {
        val dest = target.child(parent, item.path.substringAfterLast('/'))
        val previous = pending?.let { target.snapshot(it.uri) }
        val existing = target.snapshot(dest)
        if (existing != null) {
            // 重命名成功后、写完成记录前进程退出。仅接受同一待提交项的完整输出。
            if (pending == null || previous != null) changed(item.path)
            verify(existing, item, checkActive)
            return existing
        }
        if (previous != null && (previous.size > item.size || previous.uri != target.child(parent, previous.name) ||
                !previous.name.startsWith("yibox-") || !previous.name.endsWith(".part"))) changed(item.path)
        val temp = previous?.uri ?: target.child(parent, "yibox-${UUID.randomUUID()}.part")
        if (previous == null) {
            checkpoint.pending(ZipCheckpoint.Pending(item.path, temp))
            target.create(temp, false)
        }
        val prefix = previous?.size ?: 0L
        var verifiedPrefix = prefix == 0L
        try {
            // 上次中途写出的前缀逐字节比对，一致才在原临时文件末尾追加，避免重复占用空间。
            val saved = if (prefix > 0) DataInputStream(target.input(temp)) else null
            saved.use { input ->
                target.append(temp).use { out ->
                    val stream = if (input == null) out else CheckedAppend(input, prefix, out, item.path)
                    source.write(item, stream) { count ->
                        if (count >= prefix) verifiedPrefix = true
                        checkActive()
                        progress(count)
                    }
                }
            }
            checkActive()
            check(target.snapshot(temp)?.size == item.size) { "无法核对写入长度，已保留原包" }
            target.publish(temp, dest)
        } catch (e: Exception) {
            // 先前留下的临时文件只登记到清理中心，前缀不匹配时也不纳入清理。
            if (previous == null) {
                if (!target.discard(temp)) onIncomplete(temp)
            } else if (verifiedPrefix) onIncomplete(temp)
            throw e
        }
        return target.snapshot(dest)?.takeIf { it.size == item.size } ?: changed(item.path)
    }

    private inner class CheckedAppend(
        val input: DataInputStream, var remaining: Long, val output: OutputStream, val path: String
    ) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var start = off
            while (remaining > 0 && start < off + len) {
                val n = minOf(remaining, buffer.size.toLong(), (off + len - start).toLong()).toInt()
                input.readFully(buffer, 0, n)
                for (i in 0 until n) if (buffer[i] != b[start + i]) changed(path)
                remaining -= n
                start += n
            }
            if (start < off + len) output.write(b, start, off + len - start)
        }
    }

    private fun changed(path: String): Nothing = error("输出文件已变化或无法核对，已停止续解并保留原包：$path")
}
