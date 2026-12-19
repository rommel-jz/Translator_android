package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.ExtractStatus
import com.rommel.translator.prefs.RecentExtractStore
import java.io.File
import java.util.UUID

/** 仅处理用户开启选项后由译盒解压、再从译盒发起安装的 APK。 */
internal object InstallCleanup {
    private const val ENABLED = "enabled"
    private fun prefs(context: Context) = context.getSharedPreferences("install_cleanup", Context.MODE_PRIVATE)
    private fun records(context: Context) = File(context.noBackupFilesDir, "install_cleanup")

    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        // 关闭时清空关联，重新打开不能再触发旧任务。
        prefs(context).edit().clear().putBoolean(ENABLED, value).apply()
    }

    fun batchId(context: Context, uri: Uri): String? =
        if (enabled(context)) prefs(context).getString(uri.toString(), null) else null

    /** 同一 APK 从另一个已授权目录打开时，树 URI 不同，文档提供方和文档 ID 不变。 */
    fun registeredApk(context: Context, uri: Uri): Uri? {
        if (!enabled(context)) return null
        if (batchId(context, uri) != null) return uri
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        return prefs(context).all.keys.asSequence()
            .filter { it.startsWith("content://") }
            .map(Uri::parse)
            .firstOrNull { candidate ->
                candidate.authority == uri.authority &&
                    runCatching { DocumentsContract.getDocumentId(candidate) }.getOrNull() == id
            }
    }

    /** 先写入本次工作目录。仅在发布全部完成后启用清单，失败或取消时随工作目录清掉。 */
    class Recorder(private val context: Context, workDir: File) : AutoCloseable {
        private val file = File(workDir, "cleanup.pending")
        private val stream = runCatching { file.outputStream().buffered() }.getOrNull()
        private var writer = stream?.let { InstallCleanupPlan.Writer(it) }

        fun add(entry: TrackedFile?) {
            val log = writer ?: return
            if (entry == null || entry.modified <= 0 || runCatching { log.add(entry) }.isFailure) writer = null
        }

        fun register(published: SafOutput.Published, sources: List<TrackedFile>, sourceCount: Int): Boolean {
            val log = writer ?: return false
            if (log.apkUris.isEmpty() || published.directories.firstOrNull() != published.uri) return false
            return runCatching {
                log.finish(published.directories.map(Uri::toString), sources, sourceCount)
                stream?.close()
                synchronized(InstallCleanup) {
                    if (!enabled(context)) return false
                    val id = UUID.randomUUID().toString()
                    val dir = records(context).apply { mkdirs() }
                    if (!file.renameTo(File(dir, id))) return false
                    val edit = prefs(context).edit()
                    for (uri in log.apkUris) edit.putString(uri, id)
                    edit.apply()
                }
                true
            }.getOrDefault(false)
        }

        override fun close() {
            runCatching { stream?.close() }
        }
    }

    /** 只清除已失去 APK 关联的私有记录，不接触用户文档。 */
    @Synchronized
    fun discardUnusedRecords(context: Context) {
        val used = prefs(context).all.values.filterIsInstance<String>().toSet()
        records(context).listFiles()?.filter { it.isFile && it.name !in used }?.forEach { it.delete() }
    }

    @Synchronized
    fun finish(context: Context, apk: Uri, id: String, confirmed: Boolean): CleanupResult {
        val store = prefs(context)
        if (!confirmed || batchId(context, apk) != id || ExtractStatus.state.value.running) return CleanupResult.Keep
        val file = File(records(context), id)
        fun read(visit: (TrackedFile) -> Unit = {}) =
            file.inputStream().buffered().use { InstallCleanupPlan.readFrom(it, visit) }
        val plan = runCatching { read() }.getOrNull() ?: return CleanupResult.Keep
        if (plan.directories.isEmpty() || plan.apks.any { store.getString(it.uri, null) != id }) return CleanupResult.Keep
        val key = "installed:$id"
        fun active() = batchId(context, apk) == id && !ExtractStatus.state.value.running
        val result = plan.afterInstall(
            apk.toString(), enabled(context), confirmed, store.getStringSet(key, emptySet()).orEmpty(),
            snapshot = { CleanupDocuments.snapshot(context, Uri.parse(it)) },
            forEachOutput = { visit -> read(visit) },
            deleteFile = { active() && delete(context, Uri.parse(it)) },
            deleteIfEmpty = { active() && deleteEmptyDirectory(context, Uri.parse(it)) },
            canDeleteSource = { CleanupDocuments.supportsDelete(context, Uri.parse(it)) }
        )
        when (result) {
            CleanupResult.Keep -> Unit
            is CleanupResult.Wait -> store.edit().putStringSet(key, result.installed).apply()
            is CleanupResult.Done -> {
                val edit = store.edit().remove(key)
                plan.apks.forEach { edit.remove(it.uri) }
                edit.apply()
                file.delete()
                val root = Uri.parse(plan.directories.first())
                if (result.rootRemoved) RecentExtractStore.removeOutput(context, root)
                val current = ExtractStatus.state.value
                if (current.done && current.outputUri == root) ExtractStatus.reset()
            }
        }
        return result
    }

    private fun delete(context: Context, uri: Uri): Boolean = runCatching {
        enabled(context) && !ExtractStatus.state.value.running &&
            CleanupDocuments.delete(context, uri)
    }.getOrDefault(false)

    private fun deleteEmptyDirectory(context: Context, uri: Uri): Boolean = runCatching {
        val resolver = context.contentResolver
        if (resolver.getType(uri) != Document.MIME_TYPE_DIR) return false
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri))
        val empty = resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
            !it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                !it.extras.containsKey(DocumentsContract.EXTRA_ERROR) && !it.moveToFirst()
        } ?: false
        empty && delete(context, uri)
    }.getOrDefault(false)
}
