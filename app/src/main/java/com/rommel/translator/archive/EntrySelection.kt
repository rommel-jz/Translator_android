package com.rommel.translator.archive

/** 预览和解压按同一遍历顺序计数，只比较文件。目录只随所选文件创建。 */
internal class EntrySelection(entries: List<PreviewEntry>) {
    private val targets = entries.associateBy { it.index }
    private var index = 0
    private var found = 0
    val bytes: Long

    init {
        require(entries.size in 1..PreviewEntry.MAX_SELECTED && entries.size == targets.size &&
            entries.all { !it.isDirectory && it.index >= 0 && it.size >= 0 && it.name.isNotEmpty() } &&
            entries.sumOf { it.name.length.toLong() } <= PreviewEntry.MAX_PATH_CHARS
        ) { "所选条目无效或超出限制，请重新预览" }
        bytes = entries.fold(0L) { sum, entry -> Math.addExact(sum, entry.size) }
    }

    fun estimate() = ArchivePreview(emptyList(), targets.size, bytes, false,
        largestFile = targets.values.maxOf { it.size })

    fun include(name: String, size: Long): Boolean {
        val expected = targets[index++] ?: return false
        check(expected.name == name && expected.size == size) { "压缩包内容已变化，请重新预览" }
        found++
        return true
    }

    fun verify() {
        check(found == targets.size) { "未找到全部所选文件，请重新预览" }
    }
}
