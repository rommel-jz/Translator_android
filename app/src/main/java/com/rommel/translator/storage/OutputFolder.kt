package com.rommel.translator.storage

import com.rommel.translator.archive.availableName

/** 先记录目标层已有的名称和 ID，再按提供方实际返回的结果登记新项。 */
internal class OutputFolder(
    private val docs: TreeDocuments, private val id: String, private val protectedIds: Set<String> = emptySet()
) {
    private val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
    private val ids = hashSetOf(id)

    init {
        for (existing in docs.existing(id)) {
            names.add(existing.name)
            ids.add(existing.docId)
        }
    }

    fun create(name: String, directory: Boolean = false): FileEntry {
        require(validDocumentName(name)) { "文件名无效" }
        val requested = availableName(names, name, directory)
        val mime = if (directory) DIRECTORY_MIME else "application/octet-stream"
        val child = docs.createDocument(id, requested, mime)
        check(child.isNotBlank() && child !in protectedIds && ids.add(child) && docs.isDirectChild(id, child)) {
            "存储服务没有新建独立文件或文件夹"
        }
        val created = docs.entry(child)
        check(created != null && created.docId == child && created.isDir == directory &&
            (directory || created.size <= 0L) && validDocumentName(created.name) && names.add(created.name)) {
            "无法核对新建的文件或文件夹"
        }
        return created
    }
}
