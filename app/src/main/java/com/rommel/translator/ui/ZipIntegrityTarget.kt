package com.rommel.translator.ui

import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.VolumeResolver

/** 取分组中唯一成员的原名。单独的 game.zip.001 也会显示成 game.zip。 */
internal fun canInspectZip(singleName: String?, volumeIssue: String?): Boolean =
    singleName != null && volumeIssue == null && VolumeResolver.isArchiveName(singleName) &&
        !VolumeResolver.isVolumePart(singleName) && VolumeResolver.formatFromName(singleName) == ArchiveFormat.ZIP

/** 文件页会逐卷列出文件。只核对当前项所属组，搜索隐藏的同组成员也必须计入。 */
internal fun canInspectZip(item: FileEntry, directory: List<FileEntry>): Boolean {
    if (item.isDir || !canInspectZip(item.name, null)) return false
    val group = VolumeResolver.groupKey(item.name)
    return directory.singleOrNull { !it.isDir && VolumeResolver.groupKey(it.name) == group } == item
}
