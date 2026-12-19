package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.ExtractStatus
import com.rommel.translator.prefs.RecentExtractStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import java.io.File

/** 仅展示可核对的普通批次和未完成输出。安装后清理及重试清单由 InstallCleanup 独占。 */
internal object ManualCleanup {
    private const val LIMIT = 20
    private const val DAY = 24 * 60 * 60 * 1000L
    private val working = MutableStateFlow(false)
    val active = working.asStateFlow()

    private fun records(context: Context) = File(context.noBackupFilesDir, "cleanup_history")

    private fun history(dir: File) = dir.listFiles().orEmpty()
        .filter { it.isFile && it.extension == "list" }
        .sortedByDescending { it.lastModified() }

    fun register(context: Context, pending: File, incomplete: Boolean = false) =
        register(records(context), pending, incomplete)

    internal fun register(dir: File, pending: File, incomplete: Boolean = false): Boolean {
        dir.mkdirs()
        if (!pending.renameTo(ManualPlan.newFile(dir, incomplete))) return false
        // 仅轮换私有清单，不碰用户文件。
        history(dir).drop(LIMIT).forEach { it.delete() }
        return true
    }

    data class Inventory(
        val plans: List<ManualPlan>,
        val cache: List<TrackedFile>
    )

    data class Selection(
        val outputs: Set<ManualPlan> = emptySet(),
        val sources: Set<ManualPlan> = emptySet(),
        val cache: List<TrackedFile> = emptyList()
    ) {
        val files get() = outputs.sumOf { it.output.count } + sources.sumOf { it.source.count } + cache.size
        val folders get() = outputs.sumOf { it.folderCount }
        val items get() = files + folders
        val size get() = outputs.sumOf { it.output.size } + sources.sumOf { it.source.size } + cache.sumOf { it.size }
    }

    data class Report(val deleted: Int, val bytes: Long, val skipped: Int)

    /** 只看已知缓存目录中的过期临时文件，不递归，不清理更新安装包或解压中的文件。 */
    internal fun idleCache(root: File, now: Long): List<TrackedFile> = buildList {
        for (folder in listOf("share_tmp", "open_tmp", "preview_work", "extract_work")) {
            val dir = File(root.canonicalFile, folder)
            if (dir.canonicalFile != dir.absoluteFile) continue
            for (file in dir.listFiles().orEmpty()) {
                if (folder == "open_tmp" && file.name != "default_test.zip") continue
                if (folder == "share_tmp" && file.extension != "zip") continue
                val updated = file.lastModified()
                if (updated in 1..(now - DAY) && file.isFile && file.canonicalFile == file.absoluteFile) {
                    add(TrackedFile(file.path, file.name, file.length(), updated))
                }
            }
        }
    }

    /** 枚举直接子项。非空目录中可能有允许单独清理的空子目录。 */
    private fun directoryChildren(context: Context, parent: Uri, checkActive: () -> Unit): List<String>? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE)
        return context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return null
            val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val type = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val results = mutableListOf<String>()
            while (cursor.moveToNext()) {
                checkActive()
                if (cursor.isNull(id) || cursor.isNull(type)) return null
                results.add(DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(id)).toString())
            }
            results
        }
    }

    suspend fun scan(context: Context): Inventory {
        val coroutine = currentCoroutineContext()
        // 重复解压同一份原包时只展示一次原包大小。
        val seenSources = mutableSetOf<String>()
        val access = SourceAccess.capture(context)
        val plans = history(records(context)).take(LIMIT).mapNotNull { file ->
            coroutine.ensureActive()
            runCatching {
                ManualPlan.inspect(file, seenSources, access = access, directoryExists = { uri ->
                    coroutine.ensureActive()
                    context.contentResolver.getType(Uri.parse(uri)) == Document.MIME_TYPE_DIR
                }, rootMatches = { root, location ->
                    coroutine.ensureActive()
                    CleanupDocuments.rootMatches(context, root, location)
                }, directoryChildren = { uri ->
                    directoryChildren(context, Uri.parse(uri)) { coroutine.ensureActive() }
                }) { uri ->
                    coroutine.ensureActive()
                    CleanupDocuments.snapshot(context, Uri.parse(uri))
                }
            }.getOrNull()?.takeIf { it.hasOutput || it.reviewRequired || it.source.count > 0 }
        }
        coroutine.ensureActive()
        return Inventory(plans, idleCache(context.cacheDir, System.currentTimeMillis()))
    }

    /** 首页快捷删除与清理中心互斥，确认后仍须复核解压前记录的整组源卷。 */
    suspend fun removeSources(context: Context, result: ExtractState, installing: () -> Boolean): String {
        val plan = result.sourceDeletePlan ?: return "无法核对原包，已保留原包"
        if (!working.compareAndSet(false, true)) return "已有清理任务在运行"
        try {
            val coroutine = currentCoroutineContext()
            fun safe() = coroutine.isActive && ExtractStatus.state.value === result && !installing()
            if (!safe()) return "任务状态已变化，已保留原包"
            val cleanup = SourceCleanup.remove(
                plan.sources, plan.sources.size, enabled = true, verified = true, access = plan.access,
                snapshot = { CleanupDocuments.snapshot(context, Uri.parse(it)) },
                canDelete = { safe() && CleanupDocuments.supportsDelete(context, Uri.parse(it)) },
                delete = { safe() && CleanupDocuments.delete(context, Uri.parse(it)) }
            )
            if (cleanup.deleted > 0 || cleanup.retired) {
                ExtractStatus.update { active ->
                    if (active.sourceDeletePlan === plan) active.copy(
                        sourceDeletePlan = if (cleanup.retired) null else plan.afterDeleting(cleanup.deleted)
                    )
                    else active
                }
            }
            return cleanup.notice
        } finally {
            working.value = false
        }
    }

    /** 提交后只允许删除用户刚确认的条目。解压或安装开始时停止删除，保留剩余记录。 */
    suspend fun remove(context: Context, selection: Selection, installing: () -> Boolean): Report {
        check(working.compareAndSet(false, true)) { "已有清理任务在运行" }
        try {
            val coroutine = currentCoroutineContext()
            fun safe() = coroutine.isActive && !ExtractStatus.state.value.running && !installing()
            var deleted = 0
            var bytes = 0L
            for (batch in selection.outputs + selection.sources) {
                coroutine.ensureActive()
                if (!safe()) break
                val result = runCatching {
                    batch.run(
                        batch in selection.outputs, batch in selection.sources,
                        snapshot = { CleanupDocuments.snapshot(context, Uri.parse(it)) },
                        canDelete = { safe() && CleanupDocuments.supportsDelete(context, Uri.parse(it)) },
                        delete = { safe() && CleanupDocuments.delete(context, Uri.parse(it)) },
                        hasDescendant = { root, child ->
                            if (safe()) CleanupDocuments.isDescendant(context, root, child) else null
                        },
                        rootMatches = { root, location ->
                            if (safe()) CleanupDocuments.rootMatches(context, root, location) else null
                        },
                        deleteEmpty = {
                            safe() && InstallCleanup.deleteEmptyDirectory(context, Uri.parse(it), batch.rootUri, ::safe) == true
                        }
                    )
                }.getOrNull() ?: continue
                deleted += result.files + result.folders
                bytes += result.bytes
                val uri = Uri.parse(result.root)
                if (result.removedRoot) RecentExtractStore.removeOutput(context, uri)
                ExtractStatus.update { state ->
                    when {
                        state.running -> state
                        result.removedRoot || batch in selection.outputs && result.files > 0 ->
                            state.afterOutputCleanup(result.root)
                        state.outputUri == uri && batch in selection.sources -> state.copy(sourceDeletePlan = null)
                        else -> state
                    }
                }
            }
            if (selection.cache.isNotEmpty() && safe()) {
                val current = idleCache(context.cacheDir, System.currentTimeMillis()).toSet()
                for (item in selection.cache) {
                    coroutine.ensureActive()
                    if (!safe()) break
                    val file = File(item.uri)
                    if (item in current && file.isFile && file.canonicalFile == file.absoluteFile &&
                        file.length() == item.size && file.lastModified() == item.modified && file.delete()) {
                        deleted++
                        bytes += item.size
                    }
                }
            }
            return Report(deleted, bytes, selection.items - deleted)
        } finally {
            working.value = false
        }
    }
}
