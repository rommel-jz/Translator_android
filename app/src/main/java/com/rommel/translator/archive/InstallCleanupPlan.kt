package com.rommel.translator.archive

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/** 用发布时的文档标识、文件名、大小与修改时间复核文件。 */
internal data class TrackedFile(val uri: String, val name: String, val size: Long, val modified: Long)

internal sealed interface CleanupResult {
    data object Keep : CleanupResult
    data class Wait(val installed: Set<String>, val remaining: Int) : CleanupResult
    data class Done(val deleted: Int, val kept: Int, val rootRemoved: Boolean) : CleanupResult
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
        deleteIfEmpty: (String) -> Boolean
    ): CleanupResult {
        if (!enabled || !confirmed || apks.none { it.uri == target }) return CleanupResult.Keep
        if (apks.any { snapshot(it.uri) != it }) return CleanupResult.Keep
        val completed = installed + target
        val remaining = apks.count { it.uri !in completed }
        if (remaining > 0) return CleanupResult.Wait(completed, remaining)

        // 只在所有源卷都能复核时清理原包，不通过文件名搜索其他文件。
        val intact = sources.size == sourceCount && sources.all { snapshot(it.uri) == it }
        var deleted = 0
        var fileCount = 0
        forEachOutput { file ->
            fileCount++
            if (snapshot(file.uri) == file && deleteFile(file.uri)) deleted++
        }
        if (intact) {
            for (source in sources) {
                if (snapshot(source.uri) != source || !deleteFile(source.uri)) break
                deleted++
            }
        }
        var removedRoot = false
        for (directory in directories.asReversed()) {
            removedRoot = deleteIfEmpty(directory)
        }
        return CleanupResult.Done(deleted, fileCount + sourceCount - deleted, removedRoot)
    }
}
