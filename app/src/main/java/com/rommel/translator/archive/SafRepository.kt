package com.rommel.translator.archive

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File

/** 用 SAF 目录树列举其中的压缩包（分卷自动聚合） */
object SafFileRepository {

    fun listArchiveFiles(context: Context, treeUri: Uri): List<ArchiveFile> {
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val raw = tree.listFiles().mapNotNull { doc ->
            val name = doc.name ?: return@mapNotNull null
            if (!doc.isFile || !VolumeResolver.isArchiveName(name)) return@mapNotNull null
            ArchiveFile(
                name = name,
                uri = doc.uri,
                size = doc.length(),
                format = ArchiveFormat.UNKNOWN
            )
        }
        return VolumeResolver.groupFiles(raw)
    }

    fun folderName(context: Context, treeUri: Uri): String =
        DocumentFile.fromTreeUri(context, treeUri)?.name ?: treeUri.toString()

    /** 尽量显示可读的文件夹名：某些文件管理器把文件夹名返回成一串哈希 ID，此时从 URI 中还原路径 */
    fun folderDisplayName(context: Context, treeUri: Uri): String {
        val docName = runCatching {
            DocumentFile.fromTreeUri(context, treeUri)?.name
        }.getOrNull().orEmpty()
        val decoded = runCatching { Uri.decode(treeUri.lastPathSegment.orEmpty()) }.getOrDefault("")
        val pathName = decoded.substringAfter(':', decoded).trim('/')
        val looksLikeHash = docName.matches(Regex("^[0-9a-fA-F]{16,}$"))
        return when {
            docName.isNotBlank() && !looksLikeHash -> docName
            pathName.isNotBlank() -> pathName
            docName.isNotBlank() -> docName
            else -> treeUri.toString()
        }
    }
}

/** 把解压到应用私有目录的结果复制到用户通过 SAF 选择的输出目录 */
object SafOutput {

    fun publishToTree(
        context: Context,
        sourceDir: File,
        treeUri: Uri,
        folderName: String,
        onProgress: (Int) -> Unit
    ): Uri {
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("无法访问输出目录，请重新选择文件夹")

        var target = tree.findFile(folderName)
        if (target == null || !target.isDirectory) {
            target = tree.createDirectory(folderName)
        }
        val outDir = target
            ?: throw IllegalStateException("无法在输出目录创建文件夹：$folderName")

        val files = sourceDir.walkTopDown().filter { it.isFile }.toList()
        val total = files.size.coerceAtLeast(1)
        val resolver = context.contentResolver
        files.forEachIndexed { idx, f ->
            val rel = f.relativeTo(sourceDir).path.replace('\\', '/')
            val doc = ensureChild(outDir, rel)
            val ok = resolver.openOutputStream(doc.uri, "wt")?.use { os ->
                f.inputStream().use { it.copyTo(os) }
                true
            } ?: false
            if (!ok) throw IllegalStateException("无法写入文件：$rel")
            onProgress((idx + 1) * 100 / total)
        }
        return outDir.uri
    }

    private fun ensureChild(parent: DocumentFile, relPath: String): DocumentFile {
        val parts = relPath.split('/').filter { it.isNotEmpty() }
        var cur = parent
        for (i in 0 until parts.size - 1) {
            val dirName = parts[i]
            val existing = cur.findFile(dirName)
            cur = if (existing != null && existing.isDirectory) {
                existing
            } else {
                cur.createDirectory(dirName)
                    ?: throw IllegalStateException("无法创建目录：$dirName")
            }
        }
        val fileName = parts.last()
        val existing = cur.findFile(fileName)
        if (existing != null && existing.isFile) return existing
        return cur.createFile("application/octet-stream", fileName)
            ?: throw IllegalStateException("无法创建文件：$fileName")
    }
}
