package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

internal object LocalZip {
    data class Published(val output: SafOutput.Published, val resumed: Int)

    /** 首次预检不通过才可回退。一旦存在断点，禁止另建同名副本、切换解码器或扩大解压范围。 */
    fun publishIfSupported(
        context: Context, req: ExtractRequest, source: TrackedFile?, nested: Boolean, checkpointFile: File,
        log: InstallCleanup.Recorder, onFile: (TrackedFile) -> Unit, checkActive: () -> Unit,
        onProgress: (String, String, Int) -> Unit, onBytes: (Long, Long) -> Unit
    ): Published? {
        val resume = checkpointFile.exists()
        fun fallback(): Published? {
            check(!resume) { "无法核对上次的 ZIP 或输出位置，已停止续解并保留原包" }
            return null
        }
        if (req.selected != null || nested && !resume || req.volumeUris.size != 1 ||
            !req.archiveName.endsWith(".zip", true) || source == null || source.modified <= 0 ||
            source.size <= 0 || req.outputTreeUri.authority != "com.android.externalstorage.documents" ||
            req.outputFolderName.isBlank() || req.outputFolderName in listOf(".", "..") ||
            req.outputFolderName.any { it in "/\\:*?\"<>|" || it < ' ' } ||
            req.outputFolderName.toByteArray().size > 240
        ) return fallback()

        val uri = req.volumeUris.single()
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return fallback()
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val zip = try {
                if (input.channel.size() != source.size) return fallback()
                DirectZip.open(input.channel, checkActive)
            } catch (_: IOException) {
                null
            } ?: return fallback()
            val identity = listOf(source.uri, source.size, source.modified, req.outputTreeUri,
                req.outputParentDocId.orEmpty(), req.outputFolderName).joinToString("\u0000")
            val target = SafZipDestination(context, req)
            val publisher = ZipPublisher(zip, target, ZipCheckpoint(checkpointFile))
            val label = if (resume) "继续解压 ZIP" else "逐文件解压 ZIP"
            onProgress(if (resume) "核对已完成文件" else label, req.archiveName, 0)
            var last = -1
            val result = publisher.run(
                identity, checkActive,
                onDirectory = { title, path -> log.directory(title, Uri.parse(path)) },
                onFile = { entry -> log.add(entry); onFile(entry) },
                onIncomplete = { log.incompleteFile(Uri.parse(it)) }
            ) { name, done, total ->
                onBytes(done, total)
                val percent = (done.toDouble() / total.coerceAtLeast(1L) * 99).toInt()
                if (percent != last) {
                    last = percent
                    onProgress(label, name, percent)
                }
            }
            onProgress("核对 ZIP 和输出", req.archiveName, 99)
            check(CleanupDocuments.snapshot(context, uri) == source && zip.unchanged(checkActive)) {
                "解压期间原包发生变化，已保留原包"
            }
            val dirs = result.directories.map(Uri::parse)
            return Published(SafOutput.Published(dirs.first(), result.title, dirs), result.resumed)
        }
    }
}
