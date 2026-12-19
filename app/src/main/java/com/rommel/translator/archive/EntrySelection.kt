package com.rommel.translator.archive

/** 预览和解压按同一遍历顺序计数，只比较文件。目录只随所选文件创建。 */
internal class EntrySelection(entries: List<PreviewEntry>) {
    private val targets = entries.associateBy { it.index }
    private var index = 0
    private var found = 0
    val bytes: Long

    init {
        require(entries.size in 1..PreviewEntry.MAX_SELECTED && entries.size == targets.size &&
            entries.all { !it.isDirectory && it.index >= 0 && it.size >= 0 && it.name.isNotEmpty() &&
                (it.zipCrc32 == null || it.zipCrc32 in 0L..0xffff_ffffL) } &&
            entries.sumOf { it.name.length.toLong() } <= PreviewEntry.MAX_PATH_CHARS
        ) { "所选条目无效或超出限制，请重新预览" }
        bytes = entries.fold(0L) { sum, entry -> Math.addExact(sum, entry.size) }
    }

    fun estimate() = ArchivePreview(emptyList(), targets.size, bytes, false,
        largestFile = targets.values.maxOf { it.size })

    fun skipLink() {
        check(targets[index++] == null) { "所选条目是无法提取的 TAR 链接，请重新预览" }
    }

    fun include(name: String, size: Long, zipCrc32: Long? = null): Boolean {
        val expected = targets[index++] ?: return false
        check(expected.name == name && expected.size == size &&
            (expected.zipCrc32 == null || expected.zipCrc32 == zipCrc32)) {
            "压缩包内容已变化，请重新预览"
        }
        found++
        return true
    }

    fun verify() {
        check(found == targets.size) { "未找到全部所选文件，请重新预览" }
    }
}
