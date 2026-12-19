package com.rommel.translator.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** 所有粘贴操作都限定在当前授权目录树中。 */
internal class SafPasteDocuments(private val context: Context, private val tree: Uri) : PasteDocuments {
    private val resolver = context.contentResolver
    private fun uri(id: String) = SafBrowser.docUri(tree, id)

    override fun entry(id: String) = SafBrowser.currentEntry(context, tree, id, rejectPartial = true)
    override fun children(id: String) =
        SafBrowser.listChildren(context, tree, id, requireComplete = true, rejectPartial = true)
    override fun existing(id: String) = SafBrowser.listChildren(context, tree, id, requireComplete = true)

    override fun isDirectChild(parent: String, id: String): Boolean {
        // 系统本地存储使用「卷名:相对路径」。避免向同一目录粘贴大量文件时反复遍历整层。
        if (tree.authority != "com.android.externalstorage.documents" || ':' !in parent) {
            return super.isDirectChild(parent, id)
        }
        val prefix = if (parent.substringAfter(':').isEmpty()) parent else "$parent/"
        return id.startsWith(prefix) && validZipName(id.removePrefix(prefix))
    }

    override fun isChild(source: String, destination: String) =
        DocumentsContract.isChildDocument(resolver, uri(source), uri(destination))

    override fun create(parent: String, name: String, source: FileEntry): String {
        val mime = if (source.isDir) Document.MIME_TYPE_DIR else source.mime.ifBlank { "application/octet-stream" }
        return createDocument(parent, name, mime)
    }

    fun createDocument(parent: String, name: String, mime: String): String {
        val created = DocumentsContract.createDocument(resolver, uri(parent), mime, name)
            ?: error("无法创建：$name")
        check(created.authority == tree.authority && DocumentsContract.isTreeUri(created) &&
            DocumentsContract.getTreeDocumentId(created) == DocumentsContract.getTreeDocumentId(tree)) {
            "存储服务未返回当前目录树中的文档"
        }
        return DocumentsContract.getDocumentId(created)
    }

    override fun input(id: String) = resolver.openInputStream(uri(id)) ?: error("无法读取文件")
    override fun output(id: String) = resolver.openOutputStream(uri(id), "wt") ?: error("无法写入文件")
    override fun removeFile(id: String) = DocumentsContract.deleteDocument(resolver, uri(id))
}
