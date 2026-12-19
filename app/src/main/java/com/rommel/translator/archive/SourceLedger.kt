package com.rommel.translator.archive

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.CRC32

/** 每个文档只保留最近一次已授权删除的代次。先登记再调用 SAF，中断时宁可保留文件。 */
internal class SourceLedger(private val file: File) {
    /** 只登记确实被选作原卷的文档，避免对普通解压输出逐项写盘。 */
    fun generation(sources: Collection<String> = emptyList()): Long? = access { state ->
        var changed = false
        for (key in sources) {
            require(key.isNotBlank())
            if (state.entries.putIfAbsent(digest(key), 0L) == null) changed = true
        }
        if (changed) {
            check(state.entries.size <= MAX_KEYS)
            save(state)
        }
        state.generation
    }

    // 清理在同一应用进程中执行。每批开始时重新读盘，批内共享最近的索引，保存后立即替换。
    fun outputTracked(key: String, version: Long): Boolean? = synchronized(monitor) {
        val state = cached?.takeIf { it.path == file.absoluteFile }?.state
            ?: access { it } ?: return@synchronized null
        if (!state.permits(key, version)) return@synchronized null
        state.entries.containsKey(digest(key))
    }

    fun permits(key: String, generation: Long): Boolean =
        access(allowCache = true) { it.permits(key, generation) } == true

    fun claim(key: String, generation: Long): Boolean = access { state ->
        if (!state.permits(key, generation)) return@access false
        val next = state.generation + 1
        cached = null
        state.entries[digest(key)] = next
        check(state.entries.size <= MAX_KEYS)
        save(State(next, state.entries))
        true
    } == true

    private class State(val generation: Long, val entries: MutableMap<ByteBuffer, Long>) {
        fun permits(key: String, version: Long): Boolean {
            if (key.isBlank() || version !in 0..generation || generation == Long.MAX_VALUE) return false
            val last = entries[digest(key)] ?: return true
            return last <= version
        }
    }

    // 文件本身会被原子替换，锁必须落在独立的固定文件上。锁文件的标志也防止丢失账本后重置为 0。
    private fun <T> access(allowCache: Boolean = false, use: (State) -> T): T? = synchronized(monitor) {
        try {
            val parent = file.absoluteFile.parentFile ?: return@synchronized null
            if (!parent.isDirectory) Files.createDirectories(parent.toPath())
            check(parent.canWrite())
            RandomAccessFile(File(parent, file.name + ".lock"), "rw").use { guard ->
                guard.channel.lock().use {
                    val path = file.toPath()
                    if (Files.notExists(path, NOFOLLOW_LINKS)) {
                        check(guard.length() == 0L)
                        save(State(0L, mutableMapOf()))
                    }
                    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    check(attrs.isRegularFile && file.canWrite() && file.canRead())
                    val previous = cached
                    val state = if (allowCache && previous != null && previous.matches(file, attrs)) {
                        previous.state
                    } else {
                        read(attrs)
                    }
                    if (guard.length() == 0L) {
                        guard.write(1)
                        guard.fd.sync()
                    }
                    use(state)
                }
            }
        } catch (_: Exception) {
            cached = null
            null
        }
    }

    // 固定长度记录避免持久化明文路径，也可在分配内存前限制清单大小。
    private fun read(attrs: BasicFileAttributes): State {
        val size = attrs.size()
        val payload = size - HEADER - 4
        check(payload in 0L..MAX_KEYS.toLong() * ROW && payload % ROW == 0L)
        val bytes = Files.readAllBytes(file.toPath())
        check(bytes.size.toLong() == size)
        // 真正领取前仍读盘对照，连续处理分卷时复用刚写出的索引。
        val previous = cached
        if (previous != null && previous.matches(file, attrs) && previous.bytes.contentEquals(bytes)) {
            return previous.state
        }
        val input = ByteBuffer.wrap(bytes)
        check(input.int == MAGIC && input.getInt(bytes.size - 4) == checksum(bytes))
        val generation = input.long
        val entries = mutableMapOf<ByteBuffer, Long>()
        while (input.remaining() > 4) {
            val id = ByteArray(32)
            input.get(id)
            val version = input.long
            check(version in 0..generation && entries.put(ByteBuffer.wrap(id), version) == null)
        }
        check((entries.values.maxOrNull() ?: 0L) == generation)
        return State(generation, entries).also { cached = Snapshot(file.absoluteFile, attrs, bytes, it) }
    }

    private fun save(state: State) {
        val bytes = ByteArray(HEADER + state.entries.size * ROW + 4)
        val out = ByteBuffer.wrap(bytes).putInt(MAGIC).putLong(state.generation)
        for ((key, value) in state.entries) out.put(key.array()).putLong(value)
        out.putInt(checksum(bytes))
        val temp = File.createTempFile("source-", ".tmp", file.absoluteFile.parentFile)
        try {
            temp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            cached = Snapshot(file.absoluteFile, attrs, bytes, state)
        } finally {
            temp.delete()
        }
    }

    private class Snapshot(
        val path: File, val attrs: BasicFileAttributes, val bytes: ByteArray, val state: State
    ) {
        fun matches(file: File, current: BasicFileAttributes) = file.absoluteFile == path &&
            attrs.fileKey() == current.fileKey() && attrs.size() == current.size() &&
            attrs.lastModifiedTime() == current.lastModifiedTime()
    }

    private companion object {
        const val MAGIC = 0x534C4701 // SLG + 版本 1
        const val HEADER = 12
        const val ROW = 40
        const val MAX_KEYS = 65_536
        val monitor = Any()
        var cached: Snapshot? = null

        fun digest(key: String) = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))
        fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes, 0, bytes.size - 4) }.value.toInt()
    }
}
