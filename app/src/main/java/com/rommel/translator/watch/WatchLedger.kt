package com.rommel.translator.watch

import com.rommel.translator.archive.BatchProgress
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 每个授权目录独立记录监听范围、文件组指纹、第一次见到的时间和处理标记。 */
internal class WatchLedger(private val file: File) {
    companion object {
        const val MAX_FILES = 12_000
        const val MAX_HISTORY = 512
        private const val VERSION = 4
        // 手动解压、切换监听配置和扫描可能来自不同协程。锁内仅访问小型私有记录。
        private val lock = Any()
    }

    private class Snapshot(
        val active: MutableMap<String, WatchMark>,
        val history: LinkedHashSet<String>,
        val scope: String,
        val version: Int
    )

    fun initialized(): Boolean = file.isFile

    fun read(): Map<String, WatchMark>? = synchronized(lock) { load()?.active }

    private fun load(): Snapshot? {
        if (!file.isFile) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val version = input.readInt()
                if (version !in 1..VERSION) return null
                val count = input.readInt()
                if (count !in 0..MAX_FILES) return null
                val result = HashMap<String, WatchMark>(count)
                repeat(count) {
                    val id = input.readUTF()
                    if (id.length != 64 || id in result) return null
                    result[id] = WatchMark(input.readLong(), input.readBoolean(), version >= 4 && input.readBoolean())
                }
                val history = linkedSetOf<String>()
                val historyCount = if (version == 1) 0 else input.readInt()
                if (historyCount !in 0..MAX_HISTORY) return null
                repeat(historyCount) {
                    val id = input.readUTF()
                    if (id.length != 64 || id in result || !history.add(id)) return null
                }
                val scope = if (version >= 3) input.readUTF() else ""
                Snapshot(result, history, scope, version).takeIf { input.read() == -1 }
            }
        } catch (_: IOException) {
            null // 丢失或截断时重新登记已有文件，不能当作空目录。
        }
    }

    fun write(marks: Map<String, WatchMark>) = synchronized(lock) {
        save(marks, emptySet(), "")
    }

    private fun save(marks: Map<String, WatchMark>, history: Set<String>, scope: String) {
        require(marks.size <= MAX_FILES)
        require(history.size <= MAX_HISTORY)
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(temp.outputStream().buffered()).use { out ->
            out.writeInt(VERSION)
            out.writeInt(marks.size)
            for ((id, mark) in marks) {
                out.writeUTF(id)
                out.writeLong(mark.firstSeen)
                out.writeBoolean(mark.handled)
                out.writeBoolean(mark.keepFiles)
            }
            out.writeInt(history.size)
            history.forEach(out::writeUTF)
            out.writeUTF(scope)
        }
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun observe(groups: List<WatchGroup>, now: Long, scope: String = ""): Map<String, WatchMark> = synchronized(lock) {
        val previous = load()
        // 下载器的临时文件或存储提供方的短暂缺项可能让一个旧包暂时不可见。
        var restored = false
        if (previous != null && previous.history.isNotEmpty()) {
            for (group in groups) {
                if (previous.history.remove(group.fingerprint)) {
                    previous.active[group.fingerprint] = WatchMark(0, true)
                    restored = true
                }
            }
        }
        // 开启子目录监听或移除独立授权时，新增覆盖的旧包只登记，不触发解压和清理。
        val changed = previous?.scope != scope
        val upgrade = previous != null && previous.version < 4
        val current = WatchPlanner.observe(previous?.active, groups, now, changed, upgrade)
        if (upgrade || changed || restored || current != previous?.active) {
            // 只记住处理过的指纹，最近消失的排在最前。未稳定的文件重新出现时重新计时。
            val history = linkedSetOf<String>()
            for ((id, mark) in previous?.active.orEmpty()) {
                if (mark.handled && id !in current) history.add(id)
                if (history.size == MAX_HISTORY) break
            }
            for (id in previous?.history.orEmpty()) {
                if (history.size == MAX_HISTORY) break
                history.add(id)
            }
            save(current, history, scope)
        }
        current
    }

    fun markHandled(ids: Collection<String>) = recordQueue(ids, BatchProgress())

    /** 退回等待的指纹必须清掉旧的处理标记，下次真正看到完整文件才从头计时。 */
    fun recordQueue(ids: Collection<String?>, progress: BatchProgress) = synchronized(lock) {
        val snapshot = load() ?: return
        val marks = snapshot.active
        var changed = false
        for ((index, id) in ids.withIndex()) {
            if (id == null) continue
            if (progress.waitingAt(index)) {
                if (marks.remove(id) != null || snapshot.history.remove(id)) changed = true
                continue
            }
            // 首次登记时保留观察时间，真正入队（含手动解压）才写入 0，避免补查重复提交。
            if (marks[id] == WatchMark(0, true) || id in snapshot.history) continue
            if (id !in marks && marks.size >= MAX_FILES) continue
            marks[id] = WatchMark(0, true)
            changed = true
        }
        if (changed) save(marks, snapshot.history, snapshot.scope)
    }
}
