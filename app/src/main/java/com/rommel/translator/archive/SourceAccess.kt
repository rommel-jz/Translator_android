package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/** 以同一提供方的文档 ID 识别原卷。不同授权树可能打开同一个文档。 */
internal class SourceAccess(
    private val ledger: SourceLedger,
    val generation: Long,
    private val keyOf: (String) -> String?
) {
    fun at(saved: Long) = SourceAccess(ledger, if (saved in 0..generation) saved else -1L, keyOf)

    fun permits(uri: String): Boolean =
        keyOf(uri)?.let { ledger.outputTracked(it, generation) } != null

    fun permitsGroup(files: List<TrackedFile>): Boolean {
        val keys = hashSetOf<String>()
        return files.all { file ->
            val key = keyOf(file.uri) ?: return false
            keys.add(key) && ledger.permits(key, generation)
        }
    }

    fun claim(uri: String): Boolean =
        keyOf(uri)?.let { ledger.claim(it, generation) } == true

    enum class Removal { DELETED, RETIRED, FAILED }

    companion object {
        /** 输出也可能在另一批次被用作原卷，必须在同一把锁里复核、登记并删除。 */
        @Synchronized
        fun removeOutput(access: SourceAccess?, path: String, delete: (String) -> Boolean): Removal {
            var tracked = false
            if (access != null) {
                val key = access.keyOf(path) ?: return Removal.RETIRED
                tracked = access.ledger.outputTracked(key, access.generation) ?: return Removal.RETIRED
                if (tracked && !access.ledger.claim(key, access.generation)) return Removal.RETIRED
            }
            return when {
                delete(path) -> Removal.DELETED
                tracked -> Removal.RETIRED
                else -> Removal.FAILED
            }
        }

        private fun documentKey(uri: Uri): String? = runCatching {
            val authority = uri.authority
            if (uri.scheme != "content" || authority.isNullOrBlank()) return null
            val id = DocumentsContract.getDocumentId(uri)
            if (id.isBlank()) null else "$authority\u0000$id"
        }.getOrNull()

        @Synchronized
        fun capture(context: Context, sources: List<Uri> = emptyList()): SourceAccess {
            val ledger = SourceLedger(File(context.noBackupFilesDir, "source_cleanup.bin"))
            val generation = ledger.generation(sources.mapNotNull(::documentKey)) ?: -1L
            return SourceAccess(ledger, generation) { documentKey(Uri.parse(it)) }
        }
    }
}
