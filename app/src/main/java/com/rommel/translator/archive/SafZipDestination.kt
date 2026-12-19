package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream
import java.io.OutputStream

/** 只有系统本地存储提供方采用“卷:相对路径”的文档 ID，其他提供方保留原发布方式。 */
internal class SafZipDestination(
    private val context: Context,
    private val request: ExtractRequest
) : ZipDestination {
    private val tree = request.outputTreeUri
    private val resolver = context.contentResolver
    private val parentId = request.outputParentDocId?.takeIf { it.isNotBlank() }
        ?: DocumentsContract.getTreeDocumentId(tree)
    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
    private fun id(uri: String) = DocumentsContract.getDocumentId(Uri.parse(uri))

    override fun newTitle() = availableName(
        SafOutput.childNames(resolver, tree, parentId), request.outputFolderName, true
    )

    override fun root(title: String) = child(document(parentId).toString(), title)

    override fun childNames(parent: String) = SafOutput.childNames(resolver, tree, id(parent))

    override fun child(parent: String, name: String): String {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name)
        val base = id(parent)
        return document(base + (if (base.endsWith(':')) "" else "/") + name).toString()
    }

    override fun isDirectory(uri: String) = resolver.query(
        Uri.parse(uri), arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE), null, null, null
    )?.use { it.moveToFirst() && it.getString(0) == id(uri) && it.getString(1) == Document.MIME_TYPE_DIR } == true

    override fun create(uri: String, directory: Boolean): String {
        val path = id(uri)
        val parent = path.substringBeforeLast('/', path.substringBefore(':') + ":")
        val name = path.substringAfterLast('/').substringAfter(':')
        val created = DocumentsContract.createDocument(
            resolver, document(parent), if (directory) Document.MIME_TYPE_DIR else "application/octet-stream", name
        )
        check(created != null) { "无法创建：$name" }
        // 提供方可能在冲突时另取名字。不能把同名旧文件当作刚创建的目标。
        val actual = DocumentsContract.getDocumentId(created)
        val actualName = actual.substringAfterLast('/').substringAfter(':')
        check(created.toString() == uri || directory && created.toString() == child(document(parent).toString(), actualName)) {
            "目标同名或名称不支持，已停止写入：$name"
        }
        return created.toString()
    }

    override fun snapshot(uri: String) = CleanupDocuments.snapshot(context, Uri.parse(uri))
    override fun exists(uri: String): Boolean =
        resolver.query(Uri.parse(uri), arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } ?: error("无法核对目标文件名")
    override fun input(uri: String): InputStream = resolver.openInputStream(Uri.parse(uri))
        ?: error("无法读取续解文件")
    override fun output(uri: String): OutputStream = resolver.openOutputStream(Uri.parse(uri), "wt")
        ?: error("无法写入解压临时文件")
    override fun publish(temp: String, dest: String): String {
        val name = id(dest).substringAfterLast('/').substringAfter(':')
        val result = DocumentsContract.renameDocument(resolver, Uri.parse(temp), name)
        return result?.toString() ?: error("无法确认文件名或已存在同名文件：$name")
    }
    override fun discard(uri: String) = CleanupDocuments.delete(context, Uri.parse(uri))
    override fun checkSpace(remaining: Long) = StorageCheck.checkOutput(context, tree, remaining)
}
