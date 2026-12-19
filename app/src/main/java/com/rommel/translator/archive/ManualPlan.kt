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
    private val included: BitSet
) {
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

    data class Result(val files: Int, val bytes: Long, val removedRoot: Boolean, val root: String)

    companion object {
        fun newFile(dir: File) = File(dir, "${UUID.randomUUID()}.list")

        fun inspect(file: File, seenSources: MutableSet<String> = mutableSetOf(), snapshot: (String) -> TrackedFile?): ManualPlan {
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
                ManualPlan(file, input.readUTF(), plan.directories.first(), output, source, included)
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
        val outputSelected = cleanOutput && output.count > 0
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
                if (outputSelected && count > removed) {
                    for (i in directories.indices.reversed()) {
                        if (deleteEmpty(directories[i])) directories.removeAt(i)
                    }
                }
                val rootRemoved = root !in directories
                val remaining = plan.sources.drop(removed)
                if (retained > 0 || remaining.isNotEmpty()) {
                    // 即使已删除结果目录也保留根 URI 作为批次标识，后续仅处理余下原卷。
                    writer.finish(if (rootRemoved) listOf(root) else directories, remaining, plan.sourceCount - removed)
                    stream.writeUTF(title)
                    keepPlan = true
                }
                Result(count, bytes, rootRemoved, root)
            }
            if (keepPlan) check(next.renameTo(newFile(file.parentFile!!))) { "剩余清单保存失败" }
            return result
        } finally {
            next.delete()
            previous.delete()
        }
    }
}
