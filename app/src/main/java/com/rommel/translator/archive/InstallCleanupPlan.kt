package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.BitSet

/** 用发布时的文档标识、文件名、大小与修改时间复核文件。 */
internal data class TrackedFile(val uri: String, val name: String, val size: Long, val modified: Long)

/** 输出根可能被整体移动，而它及其子项的文档 ID 都保持不变。 */
internal data class OutputLocation(val parentId: String, val name: String)

internal sealed interface CleanupResult {
    data object Keep : CleanupResult
    data class Wait(val installed: Set<String>, val remaining: Int) : CleanupResult
    data object Unavailable : CleanupResult
    data class Done(
        val deleted: Int, val kept: Int, val rootRemoved: Boolean,
        val retryState: String? = null
    ) : CleanupResult
}

internal data class InstallCleanupPlan(
    val apks: List<TrackedFile>,
    val directories: List<String>,
    val sources: List<TrackedFile>,
    val sourceCount: Int,
    val location: OutputLocation? = null,
    val generation: Long = 0
) {
    /** 逐条写入，避免解压目录中成千上万的文档 URI 和元数据常驻内存。 */
    class Writer(stream: OutputStream, generation: Long = 0) {
        private val out = DataOutputStream(stream).apply {
            // 旧记录均建于首次删除前。非零代次写在文件条目之前，扫描时无需缓存全部 URI。
            if (generation == 0L) writeInt(2) else {
                writeInt(3)
                writeLong(generation)
            }
        }
        val apkUris = mutableListOf<String>()

        private fun writeFile(item: TrackedFile) {
            out.writeUTF(item.uri)
            out.writeUTF(item.name)
            out.writeLong(item.size)
            out.writeLong(item.modified)
        }

        fun add(item: TrackedFile) {
            out.writeBoolean(true)
            writeFile(item)
            if (item.name.endsWith(".apk", ignoreCase = true)) apkUris.add(item.uri)
        }

        fun finish(
            directories: List<String>, sources: List<TrackedFile>, sourceCount: Int,
            location: OutputLocation? = null
        ) {
            out.writeBoolean(false)
            out.writeInt(directories.size)
            directories.forEach(out::writeUTF)
            out.writeInt(sources.size)
            sources.forEach(::writeFile)
            out.writeInt(sourceCount)
            out.writeBoolean(location != null)
            if (location != null) {
                out.writeUTF(location.parentId)
                out.writeUTF(location.name)
            }
            out.flush()
        }
    }

    companion object {
        /** 先完整校验清单，安装确认后再顺序读一遍并逐项清理。 */
        fun readFrom(
            stream: InputStream, onGeneration: (Long) -> Unit = {}, visit: (TrackedFile) -> Unit = {}
        ): InstallCleanupPlan {
            val input = DataInputStream(stream)
            val version = input.readInt()
            require(version in 1..3)
            val generation = if (version == 3) input.readLong() else 0L
            onGeneration(generation)
            fun readFile() = TrackedFile(input.readUTF(), input.readUTF(), input.readLong(), input.readLong())
            val apks = mutableListOf<TrackedFile>()
            while (input.readBoolean()) {
                val file = readFile()
                if (file.name.endsWith(".apk", ignoreCase = true)) apks.add(file)
                visit(file)
            }
            val directories = List(input.readInt()) { input.readUTF() }
            val sources = List(input.readInt()) { readFile() }
            val count = input.readInt()
            require(count >= 0)
            val location = if (version >= 2 && input.readBoolean()) {
                OutputLocation(input.readUTF(), input.readUTF())
            } else null
            return InstallCleanupPlan(apks, directories, sources, count, location, generation)
        }
    }

    fun afterInstall(
        target: String,
        enabled: Boolean,
        confirmed: Boolean,
        installed: Set<String>,
        snapshot: (String) -> TrackedFile?,
        forEachOutput: ((TrackedFile) -> Unit) -> Unit,
        deleteFile: (String) -> Boolean,
        deleteIfEmpty: (String) -> Boolean?,
        hasDescendant: (root: String, child: String) -> Boolean?,
        beginCleanup: () -> Boolean,
        rootMatches: (String, OutputLocation?) -> Boolean?,
        canDeleteSource: (String) -> Boolean = { true },
        retryState: String? = null,
        access: SourceAccess? = null
    ): CleanupResult {
        val recorded = access?.at(generation)
        if (!enabled || !confirmed || apks.none { it.uri == target }) return CleanupResult.Keep
        if (retryState != null && apks.any { it.uri !in installed }) return CleanupResult.Keep
        val completed = installed + target
        val remaining = apks.count { it.uri !in completed }
        if (remaining > 0) return CleanupResult.Wait(completed, remaining)

        // 位图随批次保存。第 0 位标记已核对全部 APK，其余依次对应原卷、目录、输出文件。
        // 重试跳过已删除和已变化的条目，即使同名文件又被放回，修改时间也完全相同。
        val skipped = BitSet.valueOf(Base64.getDecoder().decode(retryState.orEmpty()))
        val root = directories.firstOrNull() ?: return CleanupResult.Keep
        val rootBit = 1 + sourceCount
        val firstOutput = rootBit + directories.size
        val rootGone = skipped[rootBit]
        if (!rootGone) {
            when (rootMatches(root, location)) {
                false -> return CleanupResult.Keep
                null -> return CleanupResult.Unavailable
                true -> Unit
            }
        }
        // 旧版可能先删除空子目录再重试其中的文件，清单没有记录文件最初的直接父级。
        val closedDirectory = skipped.nextSetBit(rootBit) in rootBit until firstOutput
        // 重试时已删的 APK 不能再次参与核对，仍待删除的 APK 则必须全部留在原目录树中。
        if (!closedDirectory) {
            val pendingApks = if (skipped[0]) {
                val pending = mutableListOf<TrackedFile>()
                var index = firstOutput
                forEachOutput { file ->
                    if (!skipped[index++] && file.name.endsWith(".apk", ignoreCase = true)) pending.add(file)
                }
                pending
            } else apks
            for (file in pendingApks) {
                if (recorded?.permits(file.uri) == false) return CleanupResult.Keep
                val actual = snapshot(file.uri) ?: return CleanupResult.Unavailable
                if (actual != file) return CleanupResult.Keep
                when (hasDescendant(root, file.uri)) {
                    false -> return CleanupResult.Keep
                    null -> return CleanupResult.Unavailable
                    true -> Unit
                }
            }
            skipped.set(0)
        }
        if (!beginCleanup()) return CleanupResult.Keep
        var deleted = 0
        var kept = 0
        var retry = false
        var changedOutput = false
        var unknownOutput = false
        var output = firstOutput
        forEachOutput { file ->
            val index = output++
            if (skipped[index]) return@forEachOutput
            // 不能按旧 ID 访问重建目录里的同名内容。
            val retired = closedDirectory || recorded?.permits(file.uri) == false
            val actual = if (retired) null else snapshot(file.uri)
            val belongs = if (actual == file) hasDescendant(root, file.uri) else null
            val removal = if (belongs == true) SourceAccess.removeOutput(recorded, file.uri, deleteFile) else null
            when {
                retired || (actual != null && actual != file) || belongs == false ||
                    removal == SourceAccess.Removal.RETIRED -> {
                    skipped.set(index)
                    changedOutput = true
                    kept++
                }
                removal == SourceAccess.Removal.DELETED -> {
                    skipped.set(index)
                    deleted++
                }
                else -> {
                    if (belongs == null) unknownOutput = true
                    retry = true
                    kept++
                }
            }
        }
        val pendingOutput = retry
        // 原卷按顺序删除，失败即停，位图中尚未处理的原卷一定是连续的尾段。
        val firstPending = (skipped.nextClearBit(1) - 1).coerceAtMost(sourceCount)
        if (changedOutput || sources.size != sourceCount || sources.any { it.modified <= 0 }) {
            // 输出已改变或移出时，后续重试也不得删除剩余原卷。
            kept += sourceCount - firstPending
            skipped.set(1, rootBit)
        } else if (unknownOutput) {
            kept += sourceCount - firstPending
        } else if (firstPending < sourceCount) {
            val pending = sources.subList(firstPending, sourceCount)
            val expected = pending.associateBy { it.uri }
            var changed = false
            val cleanup = SourceCleanup.remove(
                pending, pending.size, enabled, confirmed,
                snapshot = { uri ->
                    snapshot(uri)?.also { if (it != expected[uri]) changed = true }
                },
                canDelete = canDeleteSource, access = recorded, delete = deleteFile
            )
            val removed = cleanup.deleted
            deleted += removed
            kept += pending.size - removed
            // 某卷确实发生变化时，永久排除剩余整组。暂时无权限时允许用户重试。
            val next = if (changed || cleanup.retired) sourceCount else firstPending + removed
            skipped.set(1, 1 + next)
            if (next < sourceCount) retry = true
        }
        var removedRoot = false
        var pendingDirectory = false
        for (index in directories.indices.reversed()) {
            if (rootGone || pendingOutput || closedDirectory && changedOutput) break
            val bit = rootBit + index
            if (skipped[bit]) continue
            if (index != 0) {
                when (hasDescendant(root, directories[index])) {
                    false -> {
                        skipped.set(bit)
                        continue
                    }
                    null -> {
                        pendingDirectory = true
                        retry = true
                        continue
                    }
                    true -> Unit
                }
            }
            if (index == 0 && pendingDirectory) continue
            when (deleteIfEmpty(directories[index])) {
                true -> {
                    skipped.set(bit)
                    if (index == 0) removedRoot = true
                }
                false -> Unit // 目录尚有内容，绝不递归删除。
                null -> {
                    pendingDirectory = true
                    retry = true
                }
            }
        }
        val state = if (retry) Base64.getEncoder().encodeToString(skipped.toByteArray()) else null
        return CleanupResult.Done(deleted, kept, removedRoot, state)
    }
}
