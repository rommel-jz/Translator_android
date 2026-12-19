package com.rommel.translator.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** 只在打包、关闭和复核都完成后交给系统。已交出的 URI 可能稍后才会被读取。 */
internal suspend fun prepareResultShare(
    cacheRoot: File,
    rootId: String,
    children: (String) -> List<FileEntry>,
    open: (FileEntry) -> InputStream?,
    progress: (String) -> Unit = {},
    send: (File) -> Unit
) {
    // 切回主线程前也可能收到取消请求，临时文件的所有权要跨越 withContext。
    var pending: File? = null
    try {
        val file = withContext(Dispatchers.IO) {
            val snapshots = linkedMapOf<String, List<FileEntry>>()
            fun readFolder(id: String): List<FileEntry> {
                ensureActive()
                check(id !in snapshots) { "结果中存在循环或重复目录" }
                return children(id).also { snapshots[id] = it }
            }
            val items = readFolder(rootId)
            check(items.isNotEmpty()) { "解压结果为空" }
            val dir = File(cacheRoot.canonicalFile, "share_tmp")
            check(dir.canonicalFile == dir && (dir.mkdirs() || dir.isDirectory)) {
                "无法创建分享缓存目录"
            }
            val archive = File.createTempFile("share-", ".zip", dir)
            pending = archive
            archive.outputStream().use { output ->
                writeSelectionZip(items, ZipSpeed.NORMAL, "", output,
                    children = { readFolder(it.docId) },
                    open = { open(it) ?: error("无法读取：${it.name}") },
                    progress = progress)
            }
            // 同名文件可能被替换，目录也可能增删文件。查询返回顺序不参与比较。
            for ((id, before) in snapshots) {
                ensureActive()
                val after = children(id)
                val current = after.associateBy { it.docId }
                check(current.size == after.size && before.size == after.size &&
                    before.associateBy { it.docId } == current) { "打包期间解压结果已变化，请重新分享" }
            }
            archive
        }
        currentCoroutineContext().ensureActive()
        send(file)
        pending = null
    } finally {
        pending?.let { file ->
            withContext(NonCancellable + Dispatchers.IO) { file.delete() }
        }
    }
}
