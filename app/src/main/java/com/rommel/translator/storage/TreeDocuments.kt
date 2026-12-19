package com.rommel.translator.storage

/** 目录项只保留元数据。时间未知时按最旧处理。 */
data class FileEntry(
    val docId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val isDir: Boolean,
    val modified: Long = 0L
)

internal interface TreeDocuments : WriteDocuments {
    fun children(id: String): List<FileEntry>
    fun existing(id: String): List<FileEntry> = children(id)
    fun isDirectChild(parent: String, id: String) = existing(parent).any { it.docId == id }
    fun isChild(source: String, destination: String): Boolean
    fun createDocument(parent: String, name: String, mime: String): String
}

internal const val DIRECTORY_MIME = "vnd.android.document/directory"

internal fun validDocumentName(name: String) =
    name.isNotBlank() && name != "." && name != ".." && name.none { it in "/\\\u0000" }
