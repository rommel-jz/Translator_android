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
    private val location: OutputLocation?,
    private val generation: Long,
    private val recorded: SourceAccess?,
    val output: Summary,
    val source: Summary,
    val folderCount: Int,
    val reviewRequired: Boolean,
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

        private inline fun <T> query(block: () -> T): T? = try {
            block()
        } catch (error: java.util.concurrent.CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

        fun inspect(
            file: File, seenSources: MutableSet<String> = mutableSetOf(),
            directoryExists: (String) -> Boolean = { true },
            directoryChildren: (String) -> List<String>? = { null },
            rootMatches: (String, OutputLocation?) -> Boolean? = { _, saved -> saved == null },
            access: SourceAccess? = null,
            snapshot: (String) -> TrackedFile?
        ): ManualPlan {
            val output = Summary()
            val source = Summary()
            val included = BitSet()
            return DataInputStream(file.inputStream().buffered()).use { input ->
                var index = 0
                var recorded: SourceAccess? = null
                val plan = InstallCleanupPlan.readFrom(input, onGeneration = { recorded = access?.at(it) }) { entry ->
                    if (entry.modified > 0 && recorded?.permits(entry.uri) != false && snapshot(entry.uri) == entry) {
                        included.set(index)
                        output.add(entry)
                    }
                    index++
                }
                check(plan.directories.isNotEmpty())
                if (plan.sourceCount == plan.sources.size && recorded?.permitsGroup(plan.sources) != false &&
                    plan.sources.all { it.uri !in seenSources && it.modified > 0 && snapshot(it.uri) == it }) {
                    plan.sources.forEach(source::add)
                }
                val title = input.readUTF()
                val marker = input.read()
                // 旧版普通清单有时仅保留根 URI 作为原卷的批次标识，不能据此清理同名新目录。
                val partial = file.name.endsWith(".partial.list")
                val directoryOnly = index == 0 && (marker == 1 ||
                    marker == 0 && partial && plan.sourceCount == 0 && plan.sources.isEmpty())
                val root = plan.directories.first()
                val exists = if (directoryOnly || output.count < index) query { directoryExists(root) } else false
                var review = exists == null || output.count < index && exists == true
                val verified = (output.count == 0 && exists != true) || query { rootMatches(root, plan.location) } == true
                if (!verified) {
                    included.clear()
                    review = true
                } else if (directoryOnly && exists == true) {
                    // 清单按父目录优先排列。仅检查从根目录仍能到达的已登记目录，绝不跟随陌生目录。
                    val known = plan.directories.toHashSet()
                    val reachable = hashSetOf(root)
                    val edges = hashMapOf<String, List<String>>()
                    for (uri in plan.directories) {
                        if (uri !in reachable) continue
                        if (uri != root && query { directoryExists(uri) } != true) {
                            review = true
                            continue
                        }
                        val children = query { directoryChildren(uri) }
                        if (children == null) {
                            review = true
                            continue
                        }
                        for (child in children) if (child in known) reachable.add(child)
                        if (children.all { it in known }) edges[uri] = children else review = true
                    }
                    // 本层为空，或其中全部子目录都能先清空，才可勾选。
                    val empty = hashSetOf<String>()
                    for (i in plan.directories.indices.reversed()) {
                        val uri = plan.directories[i]
                        val children = edges[uri] ?: continue
                        if (children.all { it in empty }) {
                            included.set(i)
                            empty.add(uri)
                        } else review = true
                    }
                }
                if (source.count > 0) plan.sources.mapTo(seenSources) { it.uri }
                val folders = if (directoryOnly) included.cardinality() else 0
                ManualPlan(file, title, root, plan.location, plan.generation, recorded, if (verified) output else Summary(),
                    source, folders, review, included)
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
        hasDescendant: (root: String, id: String) -> Boolean?,
        rootMatches: (String, OutputLocation?) -> Boolean? = { _, saved -> saved == null },
        deleteEmpty: (String) -> Boolean
    ): Result {
        val outputSelected = cleanOutput && hasOutput
        val sourceSelected = cleanSource && source.count > 0
        if (!outputSelected && !sourceSelected) return Result(0, 0, false, "")
        if (outputSelected && query { rootMatches(rootUri, location) } != true) return Result(0, 0, false, rootUri)
        val previous = File(file.parentFile, "${file.name}.used")
        check(file.renameTo(previous)) { "清单已变化，请刷新后再试" }
        val next = File(file.parentFile, "${file.name}.pending")
        var count = 0
        var bytes = 0L
        var retained = 0
        var keepPlan = false
        try {
            val result = DataOutputStream(next.outputStream().buffered()).use { stream ->
                val writer = InstallCleanupPlan.Writer(stream, generation)
                var index = 0
                val plan = previous.inputStream().buffered().use { input ->
                    InstallCleanupPlan.readFrom(input) { item ->
                        val selected = included[index++] && outputSelected
                        val actual = if (selected) snapshot(item.uri) else null
                        val belongs = if (selected && actual == item) hasDescendant(rootUri, item.uri) else null
                        val removal = if (belongs == true && canDelete(item.uri)) {
                            SourceAccess.removeOutput(recorded, item.uri, delete)
                        } else null
                        if (removal == SourceAccess.Removal.DELETED) {
                            bytes += item.size
                            count++
                        } else if (removal != SourceAccess.Removal.RETIRED &&
                            (actual == null || actual == item && belongs != false)) {
                            writer.add(item)
                            retained++
                        }
                    }
                }
                val stillHere = !outputSelected || query { rootMatches(rootUri, location) } == true
                val removed = SourceCleanup.remove(
                    plan.sources, plan.sourceCount, sourceSelected, stillHere, snapshot, canDelete, recorded, delete
                ).deleted
                count += removed
                bytes += plan.sources.take(removed).sumOf { it.size }
                val directories = plan.directories.toMutableList()
                val root = directories.first()
                if (outputSelected && stillHere && retained == 0 && (count > removed || folderCount > 0)) {
                    for (i in directories.indices.reversed()) {
                        if (folderCount > 0 && !included[i]) continue
                        if (i != 0 && hasDescendant(root, directories[i]) != true) continue
                        if (deleteEmpty(directories[i])) directories.removeAt(i)
                    }
                }
                val rootRemoved = root !in directories
                val remaining = plan.sources.drop(removed)
                // 扫描后可能新增内容，保留仍需检查的目录，下一次扫描再决定是否允许勾选。
                val keepDirectories = !rootRemoved && (hasOutput || reviewRequired)
                if (retained > 0 || remaining.isNotEmpty() || keepDirectories) {
                    // 即使已删除结果目录也保留根 URI 作为批次标识，后续仅处理余下原卷。
                    writer.finish(if (rootRemoved) listOf(root) else directories, remaining, plan.sourceCount - removed,
                        plan.location)
                    stream.writeUTF(title)
                    stream.writeBoolean(keepDirectories)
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
