package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

/** 仅用于可核对目录关系、支持原地改名的本地存储。创建和发布都必须拒绝覆盖。 */
internal interface ZipDestination {
    fun newTitle(): String
    fun root(title: String): String
    fun child(parent: String, name: String): String
    fun childNames(parent: String): Set<String>
    fun isDirectory(uri: String): Boolean
    fun exists(uri: String): Boolean
    /** 只能返回实际新建的同级文档，可能与请求的名称不同。 */
    fun create(uri: String, directory: Boolean): String
    fun snapshot(uri: String): TrackedFile?
    fun input(uri: String): InputStream
    fun output(uri: String): OutputStream
    fun publish(temp: String, dest: String): String
    fun discard(uri: String): Boolean
    fun checkSpace(remaining: Long)
}

/** 旧输出必须同时匹配相对路径、文档、元数据和 ZIP 校验值。仅向本次创建的空白临时文件写入。 */
internal class ZipPublisher(
    private val source: DirectZip,
    private val target: ZipDestination,
    private val checkpoint: ZipCheckpoint
) {
    data class Result(val title: String, val directories: List<String>, val resumed: Int, val continued: Boolean)
    private val buffer = ByteArray(64 * 1024)

    fun run(
        identity: String,
        checkActive: () -> Unit = {},
        onDirectory: (String, String) -> Unit = { _, _ -> },
        onFile: (TrackedFile) -> Unit = {},
        onIncomplete: (String) -> Unit = {},
        onCheckPartial: (String, Long, Long) -> Unit = { _, _, _ -> },
        onVerify: (String, Long, Long, Boolean) -> Unit = { _, _, _, _ -> },
        onProgress: (String, Long, Long) -> Unit
    ): Result {
        val key = identity + ":" + source.fingerprint
        val state = checkpoint.read()
        check(state == null || state.header.identity == key) { "原包或输出位置有变化，已停止续解并保留原包" }
        val title = state?.header?.title ?: target.newTitle()
        val root = target.root(title)
        val directories = linkedMapOf("" to root)
        val finished = linkedMapOf<String, TrackedFile>()
        val items = source.entries.associateBy { it.path }
        var done = 0L
        var pending = state?.pending
        fun createDirectory(uri: String, path: String) {
            val actual = target.create(uri, true)
            // 检查与创建之间仍可能出现冲突。仅登记系统刚刚创建的目录，以便手动清理。
            onDirectory(title, actual)
            if (actual != uri) changed(path)
        }
        checkActive()
        if (state == null) {
            target.checkSpace(source.totalSize)
            createDirectory(root, title)
            checkpoint.start(ZipCheckpoint.Header(key, root, title))
        } else {
            check(root == state.header.rootUri && directoryExists(root)) { "续解目录已移动或不可访问，已保留原包" }
            onDirectory(title, root)
        }
        val previous = pending?.let { part ->
            val item = items[part.path] ?: changed(part.path)
            checkPartial(root, part, item, checkActive) { count, length ->
                onCheckPartial(item.path, count, length)
            }
        }
        try {
            val records = state?.records.orEmpty()
            fun resolve(record: ZipCheckpoint.Record): String {
                checkActive()
                val parent = directories[record.path.substringBeforeLast('/', "")] ?: changed(record.path)
                val uri = target.child(parent, record.path.substringAfterLast('/'))
                if (record.uri != uri) changed(record.path)
                return uri
            }
            // 先按原顺序核实目录。即使首个文件已移动，已确认的临时文件也有完整的父目录记录。
            for (record in records) {
                if (!record.directory) continue
                val uri = resolve(record)
                if (!directoryExists(uri)) changed(record.path)
                directories[record.path] = uri
                onDirectory(title, uri)
            }
            for (record in records) {
                if (record.directory) continue
                val item = items[record.path] ?: changed(record.path)
                val file = target.snapshot(resolve(record)) ?: changed(record.path)
                if (file.modified != record.modified || file.size != record.size) changed(record.path)
                verify(file, item, checkActive) { onVerify(item.path, done + it, source.totalSize, true) }
                finished[record.path] = file
                done += file.size
            }
            val resumed = finished.size
            val partialSize = pending?.let { part ->
                val item = source.entries.firstOrNull { !it.directory && it.path !in finished }
                check(item != null && item.path == part.path) { "ZIP 续解顺序不一致，已停止写入" }
                val parent = directories[part.path.substringBeforeLast('/', "")] ?: changed(part.path)
                val dest = target.child(parent, part.path.substringAfterLast('/'))
                val size = previous?.size ?: target.snapshot(dest)?.size ?: 0L
                if (size > item.size) changed(part.path)
                size
            } ?: 0L
            if (state != null) target.checkSpace((source.totalSize - done - partialSize).coerceAtLeast(0))

            fun ensureDirectory(path: String): String {
                directories[path]?.let { return it }
                val parent = ensureDirectory(path.substringBeforeLast('/', ""))
                val name = path.substringAfterLast('/')
                val uri = target.child(parent, name)
                checkActive()
                // 暂停或写入前一项期间可能有人新建同名目录，不能使用之前的目录列表。
                if (childExists(parent, name, uri)) changed(path)
                createDirectory(uri, path)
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
                val file = publishFile(item, parent, pending, previous, checkActive, onIncomplete) { count ->
                    onProgress(item.path, done + count, source.totalSize)
                }
                finished[item.path] = file
                checkpoint.complete(ZipCheckpoint.Record(item.path, file.uri, false, file.size, file.modified))
                pending = null
                done += file.size
            }
            check(done == source.totalSize && pending == null) { "ZIP 写入不完整，已保留原包" }
            // 解码器校验的是交给输出流的数据。发布以后再检验实际落盘内容，避免误删原包。
            var checked = 0L
            onVerify(title, checked, source.totalSize, false)
            for ((path, file) in finished) {
                checkActive()
                verify(file, items.getValue(path), checkActive) { onVerify(path, checked + it, source.totalSize, false) }
                checked += file.size
            }
            // 后续大文件的 CRC 校验可能持续数分钟，最后再快速核对所有文件的路径和元数据。
            for ((path, file) in finished) {
                checkActive()
                if (target.snapshot(file.uri) != file) changed(path)
            }
            for ((path, uri) in directories) {
                checkActive()
                if (!directoryExists(uri)) changed(path.ifEmpty { title })
            }
            return Result(title, directories.values.toList(), resumed, state != null)
        } catch (e: Exception) {
            // 保护被编辑过的输出。核实过的遗留临时文件只供手动清理，不与原包一起删除。
            if (e is ZipOutputChanged) finished.remove(e.path)
            if (pending != null && previous != null && target.snapshot(previous.uri) == previous) {
                onIncomplete(previous.uri)
            }
            throw e
        } finally {
            finished.values.forEach(onFile)
        }
    }

    private fun directoryExists(uri: String) = try {
        target.isDirectory(uri)
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun childExists(parent: String, name: String, uri: String): Boolean = try {
        target.exists(uri)
    } catch (e: IllegalArgumentException) {
        // Android 14 的本地存储在 isChildDocument 中会将不存在的子文档包装为此异常。
        if (e.message?.contains("FileNotFoundException") == true) false
        else name in target.childNames(parent)
    } catch (_: SecurityException) {
        name in target.childNames(parent)
    }

    private fun openForCheck(uri: String, path: String) = try {
        target.input(uri)
    } catch (_: FileNotFoundException) {
        changed(path)
    } catch (_: SecurityException) {
        changed(path)
    } catch (_: IllegalArgumentException) {
        changed(path)
    }

    private fun verify(
        file: TrackedFile, item: DirectZip.Item, checkActive: () -> Unit,
        progress: (Long) -> Unit = {}
    ) {
        if (item.directory || file.size != item.size) changed(item.path)
        val crc = CRC32()
        var count = 0L
        openForCheck(file.uri, item.path).use { input ->
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > item.size) changed(item.path)
                crc.update(buffer, 0, n)
                progress(count)
            }
        }
        if (count != item.size || crc.value != item.crc) changed(item.path)
    }

    private class PrefixMatched : RuntimeException()

    /** 旧临时文件只读。确认路径、快照和内容前缀一致后，才可回收它占用的空间。 */
    private fun checkPartial(
        root: String, part: ZipCheckpoint.Pending, item: DirectZip.Item, checkActive: () -> Unit,
        progress: (Long, Long) -> Unit
    ): TrackedFile? {
        val parent = item.path.split('/').dropLast(1).fold(root, target::child)
        val file = target.snapshot(part.uri) ?: run {
            // 只有确认临时文件缺失才可从头写；同名目录或无法读取的文件都必须保留。
            if (!directoryExists(parent) ||
                target.childNames(parent).any { target.child(parent, it) == part.uri }) changed(item.path)
            return null
        }
        if (item.directory || file.size > item.size || !partName.matches(file.name) ||
            file.uri != target.child(parent, file.name)) changed(item.path)
        if (file.size > 0) progress(0, file.size)
        if (file.size == item.size) {
            verify(file, item, checkActive) { progress(it, file.size) }
        } else if (file.size > 0L) {
            DataInputStream(openForCheck(file.uri, item.path)).use { input ->
                var remaining = file.size
                val compare = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        checkActive()
                        var start = off
                        while (start < off + len) {
                            val n = minOf(remaining, buffer.size.toLong(), (off + len - start).toLong()).toInt()
                            input.readFully(buffer, 0, n)
                            for (i in 0 until n) if (buffer[i] != b[start + i]) changed(item.path)
                            remaining -= n
                            progress(file.size - remaining, file.size)
                            if (remaining == 0L) throw PrefixMatched()
                            start += n
                        }
                    }
                }
                try {
                    source.write(item, compare) {}
                } catch (_: PrefixMatched) {
                    // 只解码到断点，完整性在新文件写入和回读时核对。
                }
                if (remaining != 0L || input.read() != -1) changed(item.path)
            }
        }
        if (target.snapshot(part.uri) != file) changed(item.path)
        return file
    }

    private fun publishFile(
        item: DirectZip.Item, parent: String, pending: ZipCheckpoint.Pending?, partial: TrackedFile?,
        checkActive: () -> Unit, onIncomplete: (String) -> Unit, progress: (Long) -> Unit
    ): TrackedFile {
        val name = item.path.substringAfterLast('/')
        val dest = target.child(parent, name)
        val previous = partial.takeIf { pending != null }
        if (childExists(parent, name, dest)) {
            // 重命名成功后、写完成记录前进程退出。仅接受同一待提交项的完整输出。
            if (pending == null || previous != null) changed(item.path)
            val existing = target.snapshot(dest) ?: changed(item.path)
            verify(existing, item, checkActive, progress)
            return existing
        }

        fun rename(temp: String): TrackedFile {
            // 用户可能在暂停或写大文件期间放入同名项。改名前再查一次，避免 SAF 自动产生副本。
            if (childExists(parent, name, dest)) changed(item.path)
            val actual = target.publish(temp, dest)
            val file = target.snapshot(actual) ?: changed(item.path)
            if (actual != dest) {
                // 查询和改名之间仍可能发生冲突，仅把本目录内、内容正确的系统副本登记为残留。
                if (actual == target.child(parent, file.name) && actual != temp && file.size == item.size) {
                    verify(file, item, checkActive)
                    onIncomplete(actual)
                }
                changed(item.path)
            }
            if (file.size != item.size) changed(item.path)
            return file
        }
        if (previous != null) {
            checkActive()
            if (target.snapshot(previous.uri) != previous) changed(item.path)
            if (previous.size == item.size) {
                return rename(previous.uri)
            }
            // Android 14 上跨进程追加可能把断点所在页的末尾写成零。仅重写未完成的条目。
            check(target.discard(previous.uri)) { "无法移除已核对的临时文件，已保留原包" }
        }
        val temp = target.child(parent, "yibox-${UUID.randomUUID()}.part")
        checkpoint.pending(ZipCheckpoint.Pending(item.path, temp))
        if (target.create(temp, false) != temp) changed(item.path)
        val writtenCrc = CRC32()
        var written = 0L
        try {
            target.output(temp).use { out ->
                source.write(item, CheckedOutputStream(out, writtenCrc)) { count ->
                    written = count
                    checkActive()
                    progress(count)
                }
            }
            checkActive()
            check(target.snapshot(temp)?.size == item.size) { "无法核对写入长度，已保留原包" }
            return rename(temp)
        } catch (e: Exception) {
            // 取消时同名临时文件也可能已被替换。只清理与刚写出内容一致的文件。
            val file = target.snapshot(temp)
            if (file != null && file.size == written) {
                val ours = try {
                    verify(file, item.copy(size = written, crc = writtenCrc.value), {})
                    target.snapshot(temp) == file
                } catch (_: Exception) { false }
                if (ours && !target.discard(temp)) onIncomplete(temp)
            }
            throw e
        }
    }

    private val partName = Regex("yibox-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}[.]part")
    private fun changed(path: String): Nothing = throw ZipOutputChanged(path)
}

internal class ZipOutputChanged(val path: String) :
    IllegalStateException("解压结果有变化或无法核对，已停止写入并保留原包：$path")
