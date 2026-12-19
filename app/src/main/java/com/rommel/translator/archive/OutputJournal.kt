package com.rommel.translator.archive

import java.io.DataOutputStream
import java.io.File

/** 发布途中逐项记账。异常退出时只登记已核对的输出，原包和安装清理均不参与。 */
internal class OutputJournal(
    workDir: File,
    private val willResume: () -> Boolean = { false },
    private val parentId: String? = null,
    generation: Long = 0,
    private val saveManual: (File, Boolean) -> Boolean
) : AutoCloseable {
    private val pending = File(workDir, "cleanup.pending")
    private val stream = runCatching { DataOutputStream(pending.outputStream().buffered()) }.getOrNull()
    private var writer = stream?.let { InstallCleanupPlan.Writer(it, generation) }
    private val directories = mutableListOf<String>()
    private var title = ""
    private var verified = true
    private var hasFiles = false

    fun directory(outputTitle: String, uri: String) {
        if (directories.isEmpty()) title = outputTitle
        directories.add(uri)
    }

    fun add(entry: TrackedFile?) {
        val log = writer ?: return
        hasFiles = true
        if (entry == null || entry.modified <= 0) {
            verified = false
            return
        }
        if (runCatching { log.add(entry) }.isFailure) writer = null
    }

    fun register(
        sources: List<TrackedFile>,
        sourceCount: Int,
        install: ((File, List<String>) -> Boolean)? = null
    ): Boolean {
        if (!verified || install != null && writer?.apkUris.isNullOrEmpty()) return false
        return finish(sources, sourceCount, false, install)
    }

    private fun finish(
        sources: List<TrackedFile>, sourceCount: Int, incomplete: Boolean,
        install: ((File, List<String>) -> Boolean)?
    ): Boolean {
        val log = writer ?: return false
        if (directories.isEmpty()) return false
        writer = null
        return runCatching {
            val location = parentId?.let { OutputLocation(it, title) }
            log.finish(directories, sources, sourceCount, location)
            val data = requireNotNull(stream)
            if (install == null) {
                data.writeUTF(title)
                data.writeBoolean(!hasFiles)
            }
            data.close()
            if (install == null) saveManual(pending, incomplete) else install(pending, log.apkUris)
        }.getOrDefault(false)
    }

    override fun close() {
        // use 在取消和写入失败时也会关闭日志，此时绝不能登记原卷。
        // 系统重建服务时，断点中的文件将由下一轮重新核对和登记，不能同时列为残留。
        if (!willResume()) finish(emptyList(), 0, true, null)
        runCatching { stream?.close() }
    }
}
