package com.rommel.translator.archive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.ExtractStatus
import com.rommel.translator.prefs.RecentExtractStore
import com.rommel.translator.watch.WatchControl
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import java.io.File
import java.util.UUID

/** 仅处理用户开启选项后由译盒解压、再从译盒发起安装的 APK。 */
internal object InstallCleanup {
    private const val ENABLED = "enabled"
    private const val RETRY = "retry:"
    private const val ORIGIN = "origin:"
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
            return !store.contains(RETRY + batch) &&
                WatchControl.config(context).value.allowRegisteredCleanup(store.getString(ORIGIN + batch, null), false)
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

    /** 只有完整发布的批次才允许登记安装后自动清理。 */
    class Recorder(
        private val context: Context, workDir: File, parentId: String, generation: Long,
        willResume: () -> Boolean = { false }
    ) : AutoCloseable {
        private val journal = OutputJournal(workDir, willResume, parentId, generation) { file, incomplete ->
            ManualCleanup.register(context, file, incomplete)
        }

        fun directory(title: String, uri: Uri) = journal.directory(title, uri.toString())
        fun add(entry: TrackedFile?) = journal.add(entry)
        fun incompleteFile(uri: Uri) = add(CleanupDocuments.snapshot(context, uri))

        fun register(
            published: SafOutput.Published,
            sources: List<TrackedFile>,
            sourceCount: Int,
            trackForInstall: Boolean = true,
            watchToken: String? = null
        ): Boolean {
            if (published.directories.firstOrNull() != published.uri) return false
            if (!trackForInstall) return journal.register(sources, sourceCount)
            return journal.register(sources, sourceCount) { file, apks ->
                synchronized(InstallCleanup) {
                    if (!enabled(context) || !WatchControl.allowCleanup(context, watchToken)) return@synchronized false
                    val id = UUID.randomUUID().toString()
                    val dir = records(context).apply { mkdirs() }
                    if (!file.renameTo(File(dir, id))) return@synchronized false
                    val edit = prefs(context).edit().putString(ORIGIN + id, watchToken.orEmpty())
                    for (uri in apks) edit.putString(uri, id)
                    edit.apply()
                    true
                }
            }
        }

        override fun close() = journal.close()
    }

    /** 只清除已失去 APK 关联的私有记录，不接触用户文档。 */
    @Synchronized
    fun discardUnusedRecords(context: Context) {
        val used = prefs(context).all.values.filterIsInstance<String>().toSet()
        records(context).listFiles()?.filter { it.isFile && it.name !in used }?.forEach { it.delete() }
    }

    fun finish(
        context: Context, apk: Uri, id: String, confirmed: Boolean,
        betweenItems: ((String) -> Unit)? = null
    ): CleanupResult {
        if (!confirmed) return CleanupResult.Keep
        return clean(context, id, apk, betweenItems)
    }

    /** 手动重试仅能使用上次已确认全部 APK 安装成功的回执。 */
    fun retry(context: Context, id: String): CleanupResult = clean(context, id, null)

    @Synchronized
    private fun clean(
        context: Context, id: String, receipt: Uri?, betweenItems: ((String) -> Unit)? = null
    ): CleanupResult {
        val store = prefs(context)
        val key = "installed:$id"
        val retryKey = RETRY + id
        val runningKey = "cleaning:$id"
        val retryState = store.getString(retryKey, null)
        val origin = store.getString(ORIGIN + id, null)
        fun allowed() = WatchControl.config(context).value.allowRegisteredCleanup(origin, receipt == null)
        // 仅解压服务自身能在两项之间同步清理，回执线程和手动重试仍须等解压停写。
        fun safe() = betweenItems != null || !ExtractStatus.state.value.running
        if (!enabled(context) || !safe()) return CleanupResult.Keep
        // 系统重复回执不可重放失败任务，手动重试也不能启动未收到完整回执的任务。
        if ((receipt == null) != (retryState != null)) return CleanupResult.Keep
        val installed = store.getStringSet(key, emptySet()).orEmpty()
        val apk = receipt ?: installed.firstOrNull()?.let(Uri::parse) ?: return CleanupResult.Keep
        if (batchId(context, apk) != id) return CleanupResult.Keep
        val file = File(records(context), id)
        fun read(visit: (TrackedFile) -> Unit = {}) =
            file.inputStream().buffered().use { InstallCleanupPlan.readFrom(it, visit = visit) }
        val plan = runCatching { read() }.getOrNull() ?: return CleanupResult.Keep
        if (plan.directories.isEmpty() || plan.apks.any { store.getString(it.uri, null) != id }) return CleanupResult.Keep
        fun active() = batchId(context, apk) == id && safe() && allowed()
        // 上次在删除中途退出时，旧位图可能仍允许删除已经放回的同名文件。停用这批清单。
        val result = if (!allowed() || store.getBoolean(runningKey, false)) CleanupResult.Keep else plan.afterInstall(
            apk.toString(), enabled(context), true, installed,
            snapshot = { CleanupDocuments.snapshot(context, Uri.parse(it)) },
            forEachOutput = { visit -> read(visit) },
            deleteFile = { path ->
                runCatching { active() && CleanupDocuments.delete(context, Uri.parse(path)) }.getOrDefault(false)
            },
            deleteIfEmpty = { child ->
                if (active()) deleteEmptyDirectory(context, Uri.parse(child), plan.directories.first()) { active() }
                else null
            },
            hasDescendant = { root, child ->
                if (active()) CleanupDocuments.isDescendant(context, root, child) else null
            },
            beginCleanup = { active() && store.edit().putBoolean(runningKey, true).commit() },
            rootMatches = { root, location -> CleanupDocuments.rootMatches(context, root, location) },
            canDeleteSource = { CleanupDocuments.supportsDelete(context, Uri.parse(it)) },
            retryState = retryState,
            access = SourceAccess.capture(context)
        )
        if (batchId(context, apk) != id) return result
        when {
            result is CleanupResult.Wait -> store.edit().putStringSet(key, result.installed).apply()
            result == CleanupResult.Unavailable || (result is CleanupResult.Done && result.retryState != null) -> {
                // 空位图表示需先恢复访问权限，再核对所有 APK。
                val progress = (result as? CleanupResult.Done)?.retryState ?: retryState.orEmpty()
                check(store.edit().putStringSet(key, installed + apk.toString()).putString(retryKey, progress)
                    .remove(runningKey).commit()) { "未能保存清理进度" }
            }
            else -> {
                val edit = store.edit().remove(key).remove(retryKey).remove(ORIGIN + id).remove(runningKey)
                plan.apks.forEach { edit.remove(it.uri) }
                edit.apply()
                file.delete()
            }
        }
        if (result is CleanupResult.Done) {
            val root = Uri.parse(plan.directories.first())
            if (result.rootRemoved) RecentExtractStore.removeOutput(context, root)
            if (betweenItems != null) betweenItems(root.toString())
            else ExtractStatus.update { it.afterOutputCleanup(root.toString()) }
        }
        return result
    }

    /** 仅删除空目录。权限或存储服务临时异常时返回 null，保留手动重试机会。 */
    internal fun deleteEmptyDirectory(
        context: Context, uri: Uri, root: String, active: () -> Boolean
    ): Boolean? = runCatching {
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
        // 读取目录可能需要等待存储服务。删除前再次检查位置及当前任务。
        if (uri.toString() != root && CleanupDocuments.isDescendant(context, root, uri.toString()) != true) return null
        if (active() && CleanupDocuments.delete(context, uri)) true else null
    }.getOrNull()
}
