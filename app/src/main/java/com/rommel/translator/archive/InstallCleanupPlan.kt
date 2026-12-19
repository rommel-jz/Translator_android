package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.BitSet

/** 用发布时的文档标识、文件名、大小与修改时间复核文件。 */
internal data class TrackedFile(val uri: String, val name: String, val size: Long, val modified: Long)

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
    val sourceCount: Int
) {
    /** 逐条写入，避免解压目录中成千上万的文档 URI 和元数据常驻内存。 */
    class Writer(stream: OutputStream) {
        private val out = DataOutputStream(stream).apply { writeInt(1) }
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

        fun finish(directories: List<String>, sources: List<TrackedFile>, sourceCount: Int) {
            out.writeBoolean(false)
            out.writeInt(directories.size)
            directories.forEach(out::writeUTF)
            out.writeInt(sources.size)
            sources.forEach(::writeFile)
            out.writeInt(sourceCount)
            out.flush()
        }
    }

    companion object {
        /** 先完整校验清单，安装确认后再顺序读一遍并逐项清理。 */
        fun readFrom(stream: InputStream, visit: (TrackedFile) -> Unit = {}): InstallCleanupPlan {
            val input = DataInputStream(stream)
            require(input.readInt() == 1)
            fun readFile() = TrackedFile(input.readUTF(), input.readUTF(), input.readLong(), input.readLong())
            val apks = mutableListOf<TrackedFile>()
            while (input.readBoolean()) {
                val file = readFile()
                if (file.name.endsWith(".apk", ignoreCase = true)) apks.add(file)
                visit(file)
            }
            val directories = List(input.readInt()) { input.readUTF() }
            val sources = List(input.readInt()) { readFile() }
            return InstallCleanupPlan(apks, directories, sources, input.readInt())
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
        canDeleteSource: (String) -> Boolean = { true },
        retryState: String? = null
    ): CleanupResult {
        if (!enabled || !confirmed || apks.none { it.uri == target }) return CleanupResult.Keep
        if (retryState != null && apks.any { it.uri !in installed }) return CleanupResult.Keep
        val completed = installed + target
        val remaining = apks.count { it.uri !in completed }
        if (remaining > 0) return CleanupResult.Wait(completed, remaining)

        // 位图随批次保存。第 0 位标记已核对全部 APK，其余依次对应原卷、目录、输出文件。
        // 重试跳过已删除和已变化的条目，即使同名文件又被放回，修改时间也完全相同。
        val skipped = BitSet.valueOf(Base64.getDecoder().decode(retryState.orEmpty()))
        if (!skipped[0]) {
            for (file in apks) {
                val actual = snapshot(file.uri) ?: return CleanupResult.Unavailable
                if (actual != file) return CleanupResult.Keep
            }
            skipped.set(0)
        }
        var deleted = 0
        var kept = 0
        var retry = false
        var output = 1 + sourceCount + directories.size
        forEachOutput { file ->
            val index = output++
            if (skipped[index]) return@forEachOutput
            val actual = snapshot(file.uri)
            when {
                actual != null && actual != file -> {
                    skipped.set(index)
                    kept++
                }
                actual == file && deleteFile(file.uri) -> {
                    skipped.set(index)
                    deleted++
                }
                else -> {
                    retry = true
                    kept++
                }
            }
        }
        // 原卷按顺序删除，失败即停，位图中尚未处理的原卷一定是连续的尾段。
        val firstPending = (skipped.nextClearBit(1) - 1).coerceAtMost(sourceCount)
        if (sources.size != sourceCount || sources.any { it.modified <= 0 }) {
            kept += sourceCount
        } else if (firstPending < sourceCount) {
            val pending = sources.subList(firstPending, sourceCount)
            val expected = pending.associateBy { it.uri }
            var changed = false
            val removed = SourceCleanup.remove(
                pending, pending.size, enabled, confirmed,
                snapshot = { uri ->
                    snapshot(uri)?.also { if (it != expected[uri]) changed = true }
                },
                canDelete = canDeleteSource, delete = deleteFile
            ).deleted
            deleted += removed
            kept += pending.size - removed
            // 某卷确实发生变化时，永久排除剩余整组。暂时无权限时允许用户重试。
            val next = if (changed) sourceCount else firstPending + removed
            skipped.set(1, 1 + next)
            if (next < sourceCount) retry = true
        }
        var removedRoot = false
        for (index in directories.indices.reversed()) {
            val bit = 1 + sourceCount + index
            if (skipped[bit]) continue
            when (deleteIfEmpty(directories[index])) {
                true -> {
                    skipped.set(bit)
                    if (index == 0) removedRoot = true
                }
                false -> Unit // 目录尚有内容，绝不递归删除。
                null -> retry = true
            }
        }
        val state = if (retry) Base64.getEncoder().encodeToString(skipped.toByteArray()) else null
        return CleanupResult.Done(deleted, kept, removedRoot, state)
    }
}
