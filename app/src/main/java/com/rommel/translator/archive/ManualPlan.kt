package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.BitSet
import java.util.UUID

/** 选择以扫描时核对过的条目为限。位图按文件在清单中的次序编号，无需在内存保存所有 URI。 */
internal class ManualPlan private constructor(
    private val file: File,
    val title: String,
    val rootUri: String,
    val output: Summary,
    val source: Summary,
    val folderCount: Int,
    private val included: BitSet
) {
    val incomplete = file.name.endsWith(".partial.list")
    val hasOutput get() = output.count > 0 || folderCount > 0

    class Summary {
        var count = 0
            private set
        var size = 0L
            private set
        val names = mutableListOf<String>()
        fun add(item: TrackedFile) {
            count++
            size += item.size
            if (names.size < 2) names.add(item.name)
        }
    }

    data class Result(val files: Int, val bytes: Long, val removedRoot: Boolean, val root: String, val folders: Int = 0)

    companion object {
        fun newFile(dir: File, incomplete: Boolean = false): File {
            val suffix = if (incomplete) ".partial.list" else ".list"
            return File(dir, "${UUID.randomUUID()}$suffix")
        }

        fun inspect(
            file: File, seenSources: MutableSet<String> = mutableSetOf(),
            directoryExists: (String) -> Boolean = { true },
            snapshot: (String) -> TrackedFile?
        ): ManualPlan {
            val output = Summary()
            val source = Summary()
            val included = BitSet()
            return DataInputStream(file.inputStream().buffered()).use { input ->
                var index = 0
                val plan = InstallCleanupPlan.readFrom(input) { entry ->
                    if (entry.modified > 0 && snapshot(entry.uri) == entry) {
                        included.set(index)
                        output.add(entry)
                    }
                    index++
                }
                check(plan.directories.isNotEmpty())
                if (plan.sourceCount == plan.sources.size &&
                    plan.sources.all { it.uri !in seenSources && it.modified > 0 && snapshot(it.uri) == it }) {
                    plan.sources.forEach(source::add)
                    plan.sources.mapTo(seenSources) { it.uri }
                }
                // 纯目录包和写首个文件前中断的记录也能在清理中心选择。
                val title = input.readUTF()
                val directoryOnly = index == 0 && input.read() == 1
                if (directoryOnly) plan.directories.forEachIndexed { i, uri ->
                    if (directoryExists(uri)) included.set(i)
                }
                val folders = if (directoryOnly) included.cardinality() else 0
                ManualPlan(file, title, plan.directories.first(), output, source, folders, included)
            }
        }
    }

    /** 用户确认后再次复核。先移走旧清单，防止部分成功后重放，未删除项目写回新清单。 */
    fun run(
        cleanOutput: Boolean,
        cleanSource: Boolean,
        snapshot: (String) -> TrackedFile?,
        canDelete: (String) -> Boolean,
        delete: (String) -> Boolean,
        deleteEmpty: (String) -> Boolean
    ): Result {
        val outputSelected = cleanOutput && hasOutput
        val sourceSelected = cleanSource && source.count > 0
        if (!outputSelected && !sourceSelected) return Result(0, 0, false, "")
        val previous = File(file.parentFile, "${file.name}.used")
        check(file.renameTo(previous)) { "清单已变化，请刷新后再试" }
        val next = File(file.parentFile, "${file.name}.pending")
        var count = 0
        var bytes = 0L
        var retained = 0
        var keepPlan = false
        try {
            val result = DataOutputStream(next.outputStream().buffered()).use { stream ->
                val writer = InstallCleanupPlan.Writer(stream)
                var index = 0
                val plan = previous.inputStream().buffered().use { input ->
                    InstallCleanupPlan.readFrom(input) { item ->
                        val selected = included[index++] && outputSelected
                        val actual = if (selected) snapshot(item.uri) else null
                        if (selected && actual == item && canDelete(item.uri) && delete(item.uri)) {
                            bytes += item.size
                            count++
                        } else if (actual == null || actual == item) {
                            writer.add(item)
                            retained++
                        }
                    }
                }
                val removed = SourceCleanup.remove(
                    plan.sources, plan.sourceCount, sourceSelected, true, snapshot, canDelete, delete
                ).deleted
                count += removed
                bytes += plan.sources.take(removed).sumOf { it.size }
                val directories = plan.directories.toMutableList()
                val root = directories.first()
                if (outputSelected && (count > removed || folderCount > 0)) {
                    for (i in directories.indices.reversed()) {
                        if (folderCount > 0 && !included[i]) continue
                        if (deleteEmpty(directories[i])) directories.removeAt(i)
                    }
                }
                val rootRemoved = root !in directories
                val remaining = plan.sources.drop(removed)
                if (retained > 0 || remaining.isNotEmpty()) {
                    // 即使已删除结果目录也保留根 URI 作为批次标识，后续仅处理余下原卷。
                    writer.finish(if (rootRemoved) listOf(root) else directories, remaining, plan.sourceCount - removed)
                    stream.writeUTF(title)
                    stream.writeBoolean(folderCount > 0 && !rootRemoved)
                    keepPlan = true
                }
                val folders = if (folderCount > 0) plan.directories.size - directories.size else 0
                Result(count, bytes, rootRemoved, root, folders)
            }
            if (keepPlan) check(next.renameTo(newFile(file.parentFile!!, incomplete))) { "剩余清单保存失败" }
            return result
        } finally {
            next.delete()
            previous.delete()
        }
    }
}
