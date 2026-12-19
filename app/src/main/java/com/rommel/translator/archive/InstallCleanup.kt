package com.rommel.translator.archive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.ExtractStatus
import com.rommel.translator.prefs.RecentExtractStore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/** 仅处理用户开启选项后由译盒解压、再从译盒发起安装的 APK。 */
internal object InstallCleanup {
    private const val ENABLED = "enabled"
    private const val RETRY = "retry:"
    private fun prefs(context: Context) = context.getSharedPreferences("install_cleanup", Context.MODE_PRIVATE)
    private fun records(context: Context) = File(context.noBackupFilesDir, "install_cleanup")

    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        // 关闭时清空关联，重新打开不能再触发旧任务。
        prefs(context).edit().clear().putBoolean(ENABLED, value).apply()
    }

    fun batchId(context: Context, uri: Uri): String? =
        if (enabled(context)) prefs(context).getString(uri.toString(), null) else null

    fun pendingRetries(context: Context) = callbackFlow<List<String>> {
        val store = prefs(context)
        fun refresh() {
            trySend(store.all.keys.filter { it.startsWith(RETRY) }.map { it.removePrefix(RETRY) })
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == ENABLED || key.startsWith(RETRY)) refresh()
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        refresh()
        awaitClose { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** 同一 APK 从另一个已授权目录打开时，树 URI 不同，文档提供方和文档 ID 不变。 */
    fun registeredApk(context: Context, uri: Uri): Uri? {
        if (!enabled(context)) return null
        val store = prefs(context)
        fun waitingForInstall(candidate: Uri): Boolean {
            val batch = batchId(context, candidate) ?: return false
            return !store.contains(RETRY + batch)
        }
        if (waitingForInstall(uri)) return uri
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        return store.all.keys.asSequence()
            .filter { it.startsWith("content://") }
            .map(Uri::parse)
            .firstOrNull { candidate ->
                candidate.authority == uri.authority && waitingForInstall(candidate) &&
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

        fun register(
            published: SafOutput.Published,
            sources: List<TrackedFile>,
            sourceCount: Int,
            trackForInstall: Boolean = true
        ): Boolean {
            val log = writer ?: return false
            if (published.directories.firstOrNull() != published.uri || trackForInstall && log.apkUris.isEmpty()) return false
            return runCatching {
                log.finish(published.directories.map(Uri::toString), sources, sourceCount)
                if (!trackForInstall) DataOutputStream(requireNotNull(stream)).writeUTF(published.title)
                stream?.close()
                if (!trackForInstall) return ManualCleanup.register(context, file)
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

    fun finish(context: Context, apk: Uri, id: String, confirmed: Boolean): CleanupResult {
        if (!confirmed) return CleanupResult.Keep
        return clean(context, id, apk)
    }

    /** 手动重试仅能使用上次已确认全部 APK 安装成功的回执。 */
    fun retry(context: Context, id: String): CleanupResult = clean(context, id, null)

    @Synchronized
    private fun clean(context: Context, id: String, receipt: Uri?): CleanupResult {
        val store = prefs(context)
        val key = "installed:$id"
        val retryKey = RETRY + id
        val retryState = store.getString(retryKey, null)
        if (!enabled(context) || ExtractStatus.state.value.running) return CleanupResult.Keep
        // 系统重复回执不可重放失败任务，手动重试也不能启动未收到完整回执的任务。
        if ((receipt == null) != (retryState != null)) return CleanupResult.Keep
        val installed = store.getStringSet(key, emptySet()).orEmpty()
        val apk = receipt ?: installed.firstOrNull()?.let(Uri::parse) ?: return CleanupResult.Keep
        if (batchId(context, apk) != id) return CleanupResult.Keep
        val file = File(records(context), id)
        fun read(visit: (TrackedFile) -> Unit = {}) =
            file.inputStream().buffered().use { InstallCleanupPlan.readFrom(it, visit) }
        val plan = runCatching { read() }.getOrNull() ?: return CleanupResult.Keep
        if (plan.directories.isEmpty() || plan.apks.any { store.getString(it.uri, null) != id }) return CleanupResult.Keep
        fun active() = batchId(context, apk) == id && !ExtractStatus.state.value.running
        val result = plan.afterInstall(
            apk.toString(), enabled(context), true, installed,
            snapshot = { CleanupDocuments.snapshot(context, Uri.parse(it)) },
            forEachOutput = { visit -> read(visit) },
            deleteFile = { active() && delete(context, Uri.parse(it)) },
            deleteIfEmpty = { if (active()) deleteEmptyDirectory(context, Uri.parse(it)) else null },
            canDeleteSource = { CleanupDocuments.supportsDelete(context, Uri.parse(it)) },
            retryState = retryState
        )
        if (batchId(context, apk) != id) return result
        when {
            result is CleanupResult.Wait -> store.edit().putStringSet(key, result.installed).apply()
            result == CleanupResult.Unavailable || (result is CleanupResult.Done && result.retryState != null) -> {
                // 空位图表示需先恢复访问权限，再核对所有 APK。
                val progress = (result as? CleanupResult.Done)?.retryState.orEmpty()
                store.edit().putStringSet(key, installed + apk.toString()).putString(retryKey, progress).commit()
            }
            else -> {
                val edit = store.edit().remove(key).remove(retryKey)
                plan.apks.forEach { edit.remove(it.uri) }
                edit.apply()
                file.delete()
            }
        }
        if (result is CleanupResult.Done) {
            val root = Uri.parse(plan.directories.first())
            if (result.rootRemoved) RecentExtractStore.removeOutput(context, root)
            ExtractStatus.update { it.afterOutputCleanup(root.toString()) }
        }
        return result
    }

    private fun delete(context: Context, uri: Uri): Boolean = runCatching {
        enabled(context) && !ExtractStatus.state.value.running &&
            CleanupDocuments.delete(context, uri)
    }.getOrDefault(false)

    /** 仅删除空目录。权限或存储服务临时异常时返回 null，保留手动重试机会。 */
    internal fun deleteEmptyDirectory(context: Context, uri: Uri, manual: Boolean = false): Boolean? = runCatching {
        val resolver = context.contentResolver
        val type = resolver.getType(uri) ?: return null
        if (type != Document.MIME_TYPE_DIR) return false
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri))
        val empty = resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return null
            !it.moveToFirst()
        } ?: return null
        if (!empty) return false
        val deleted = if (manual) {
            ManualCleanup.active.value && !ExtractStatus.state.value.running && CleanupDocuments.delete(context, uri)
        } else delete(context, uri)
        if (deleted) true else null
    }.getOrNull()
}
