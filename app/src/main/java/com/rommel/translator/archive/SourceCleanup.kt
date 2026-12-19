package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.rommel.translator.storage.SafTree
import com.rommel.translator.storage.validDocumentName
import java.util.concurrent.CancellationException

class SourceDeletePlan internal constructor(
    internal val sources: List<TrackedFile>, internal val access: SourceAccess? = null
) {
    internal fun afterDeleting(count: Int): SourceDeletePlan? = when {
        count == 0 -> this
        count >= sources.size -> null
        else -> SourceDeletePlan(sources.drop(count), access)
    }
}

/** 仅处理本次解压请求中记录的源文件，保留分卷顺序以便报告未删除的部分。 */
internal object SourceCleanup {
    private const val KEY = "delete_sources_after_extract"

    fun enabled(context: Context) =
        context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
    }

    data class Result(val deleted: Int, val notice: String, val retired: Boolean = false)

    fun sourcesForInstall(sources: List<TrackedFile>, deleteAfterExtract: Boolean) =
        if (deleteAfterExtract) emptyList() else sources

    private fun validGroup(sources: List<TrackedFile>, count: Int) =
        count > 0 && sources.size == count && sources.distinctBy { it.uri }.size == count &&
            sources.all { it.modified > 0 }

    fun quickDeletePlan(
        sources: List<TrackedFile>, count: Int, complete: Boolean, verified: Boolean, deleted: Int,
        access: SourceAccess? = null
    ): SourceDeletePlan? {
        if (!complete || !verified || !validGroup(sources, count)) return null
        val remaining = SourceDeletePlan(sources, access).afterDeleting(deleted) ?: return null
        return remaining.takeIf { access?.permitsGroup(it.sources) != false }
    }

    fun remove(
        sources: List<TrackedFile>, count: Int, enabled: Boolean, verified: Boolean,
        snapshot: (String) -> TrackedFile?,
        canDelete: (String) -> Boolean,
        access: SourceAccess? = null,
        delete: (String) -> Boolean
    ): Result = synchronized(SourceAccess) {
        if (!enabled || count == 0) return@synchronized Result(0, "")
        if (!verified) return@synchronized Result(0, "无法核对输出文件大小，已保留原包")
        if (access?.permitsGroup(sources) == false) {
            return@synchronized Result(0, "原包已由其他清理处理或无法复核，请手动检查", retired = true)
        }
        if (!validGroup(sources, count) || sources.any { snapshot(it.uri) != it }) {
            return@synchronized Result(0, "原包有变化或无法核对，已保留原包")
        }
        if (sources.any { !canDelete(it.uri) }) return@synchronized Result(0, "没有删除权限，已保留原包")
        // 先核对整组，再逐卷复核。存储服务不提供跨文档的原子删除。
        for ((index, source) in sources.withIndex()) {
            val ready = snapshot(source.uri) == source && canDelete(source.uri)
            // 先落盘，再发送删除请求。请求发出后即使中断，也不再沿用此前的授权。
            if (ready && access?.claim(source.uri) == false) {
                return@synchronized Result(index, "无法登记原包清理进度，请手动检查剩余文件", retired = true)
            }
            if (!ready || (access != null && snapshot(source.uri) != source) || !delete(source.uri)) {
                if (access != null && ready) {
                    return@synchronized Result(index, "已删除 $index 个，剩余原卷请手动检查", retired = true)
                }
                return@synchronized Result(index, if (index == 0) "原包未删除，请检查文件和删除权限"
                    else "已删除 $index 个分卷，剩余 ${count - index} 个未删除")
            }
        }
        Result(count, if (count == 1) "已删除原压缩包" else "已删除全部 $count 个分卷")
    }
}

/** 验证 SAF 文档自身的 ID 和元数据，不依赖安装器或已安装应用列表。 */
internal object CleanupDocuments {
    private val projection = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
    )
    private val externalVolume = Regex(
        "[0-9a-f]{4}-[0-9a-f]{4}|[0-9a-f]{16}|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}",
        RegexOption.IGNORE_CASE
    )

    /** 仅系统本地卷的旧文档 ID 可作为原始路径，不能用当前位置补齐旧清单。 */
    fun legacyOutputLocation(authority: String, treeId: String, rootId: String): OutputLocation? {
        if (authority != "com.android.externalstorage.documents") return null
        val volume = rootId.substringBefore(':')
        if (volume != "primary" && !externalVolume.matches(volume)) return null
        val prefix = if (treeId.endsWith(':')) treeId else "$treeId/"
        if (!rootId.startsWith(prefix)) return null
        val path = rootId.substringAfter(':', "")
        if (path.any { it == ':' || it.isISOControl() } || !path.split('/').all(::validDocumentName)) return null
        return OutputLocation(rootId.substringBeforeLast('/', "$volume:"), path.substringAfterLast('/'))
    }

    /** 整个结果目录移动后，文件仍可能属于同一根 ID。另核对根目录的原名及直接父级。 */
    fun rootMatches(context: Context, root: String, location: OutputLocation?): Boolean? {
        val uri = Uri.parse(root)
        val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return false
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return false
        val treeId = DocumentsContract.getTreeDocumentId(uri)
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return false
        if (treeId.isBlank() || id.isBlank() || id == treeId) return false
        val tree = DocumentsContract.buildTreeDocumentUri(authority, treeId)
        if (DocumentsContract.buildDocumentUriUsingTree(tree, id) != uri) return false
        val expected = location ?: legacyOutputLocation(authority, treeId, id) ?: return false
        if (expected.parentId.isBlank() || expected.parentId == id || !validDocumentName(expected.name)) return false
        return try {
            val docs = SafTree(context, tree)
            val entry = docs.entry(id) ?: return null
            entry.isDir && entry.name == expected.name && docs.isDirectChild(expected.parentId, id)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    fun snapshot(context: Context, uri: Uri): TrackedFile? = runCatching {
        if (uri.scheme != "content" || (!DocumentsContract.isTreeUri(uri) &&
                !DocumentsContract.isDocumentUri(context, uri))) return null
        val id = DocumentsContract.getDocumentId(uri)
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.getString(0) != id) return null
            if (c.isNull(1) || c.isNull(2) || c.getString(2) == Document.MIME_TYPE_DIR) return null
            if (c.isNull(3) || c.getLong(3) < 0) return null
            TrackedFile(uri.toString(), c.getString(1), c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4))
        }
    }.getOrNull()

    /** 文档移动后可能保持原 ID。无法核实时跳过本次删除，保留重试机会。 */
    fun isDescendant(context: Context, root: String, child: String): Boolean? {
        if (root == child) return false
        return runCatching {
            DocumentsContract.isChildDocument(context.contentResolver, Uri.parse(root), Uri.parse(child))
        }.getOrNull()
    }

    fun supportsDelete(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { c ->
            c.moveToFirst() && (c.getInt(0) and Document.FLAG_SUPPORTS_DELETE) != 0
        } == true
    }.getOrDefault(false)

    fun delete(context: Context, uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    }.getOrDefault(false)
}
