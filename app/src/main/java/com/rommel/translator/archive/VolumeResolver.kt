package com.rommel.translator.archive

/**
 * 分卷识别与分组（纯文件名逻辑，不访问存储）。
 *
 * 支持的分卷命名：
 * - game.part1.rar / game.part01.rar（RAR 新式分卷）
 * - game.rar + game.r00 / game.r01 ...（RAR 老式分卷）
 * - game.zip + game.z01 / game.z02 ...（ZIP 老式分卷，.zip 是最后一卷）
 * - game.7z.001 / game.zip.001 / game.tar.gz.001 ...（数字编号分卷）
 */
object VolumeResolver {

    private val PART_RAR = Regex("""^(.*)\.part(\d+)\.rar$""", RegexOption.IGNORE_CASE)
    private val NUM_EXT = Regex("""^(.*)\.(\d{3,})$""")
    private val OLD_RAR = Regex("""^(.*)\.r(\d{2,})$""", RegexOption.IGNORE_CASE)
    private val SPLIT_Z = Regex("""^(.*)\.z(\d{2,})$""", RegexOption.IGNORE_CASE)
    private val DELETE_MARKER = Regex("""[. _-]?(?:请?删[除掉]?|\(删\)|（删）|【删】|\[删])\s*$""")
    private val COPY_NUMBERS = Regex("""(?: *(?:\(\d+\)|（\d+）))+$""")

    private val ARCHIVE_SUFFIXES = listOf(
        ".tar.gz", ".tar.bz2", ".tar.xz",
        ".zip", ".rar", ".7z", ".tar", ".tgz", ".gz", ".bz2", ".tbz2", ".xz", ".txz"
    )

    private val VIDEO_SUFFIXES = listOf(".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".3gp", ".flv", ".wmv", ".mpg", ".mpeg")
    private val MEDIA_SUFFIXES = VIDEO_SUFFIXES + listOf(
        ".png", ".jpg", ".jpeg", ".jfif", ".webp", ".bmp", ".gif", ".heic", ".heif", ".avif", ".tif", ".tiff"
    )
    private val DOCUMENT_SUFFIXES = listOf(".txt", ".pdf", ".bin", ".dat")
    private val OUTPUT_SUFFIXES = ARCHIVE_SUFFIXES + MEDIA_SUFFIXES + DOCUMENT_SUFFIXES

    /** 媒体后缀只用于选择要检查的文件，实际格式由内容确定。 */
    fun isMediaName(name: String): Boolean {
        val lower = name.lowercase()
        return MEDIA_SUFFIXES.any { lower.endsWith(it) }
    }

    /** 只为常见伪装后缀和无后缀文件探测内容，避免把 APK、办公文档等 ZIP 容器当成压缩包。 */
    fun isProbeCandidate(name: String): Boolean {
        if (name.isBlank() || name.startsWith('.')) return false
        if ('.' !in name) return !name.equals("hosts", true) && !name.equals("lost+found", true)
        return isMediaName(name) || DOCUMENT_SUFFIXES.any { name.endsWith(it, ignoreCase = true) }
    }

    internal fun isVolumePart(name: String): Boolean {
        val logical = logicalName(name)
        return PART_RAR.matches(logical) || OLD_RAR.matches(logical) ||
            SPLIT_Z.matches(logical) || NUM_EXT.matches(logical)
    }

    private data class Key(val group: String, val display: String, val order: Int, val numberWidth: Int = 0)

    private fun keyOf(name: String): Key {
        PART_RAR.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("part:" + base.lowercase(), "$base.rar", n, m.groupValues[2].length)
        }
        OLD_RAR.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("rar:" + base.lowercase(), "$base.rar", n + 1, m.groupValues[2].length)
        }
        SPLIT_Z.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("zip:" + base.lowercase(), "$base.zip", n, m.groupValues[2].length)
        }
        NUM_EXT.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            if (base.isEmpty()) return@let
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("num:" + base.lowercase(), base, n, m.groupValues[2].length)
        }
        val lower = name.lowercase()
        if (lower.endsWith(".rar")) {
            val base = name.dropLast(4)
            return Key("rar:" + base.lowercase(), name, 0)
        }
        if (lower.endsWith(".zip")) {
            val base = name.dropLast(4)
            // .zip 是 .z01/.z02 分卷 zip 的最后一卷
            return Key("zip:" + base.lowercase(), name, Int.MAX_VALUE)
        }
        return Key("single:" + lower, name, 0)
    }

    private fun isArchiveOrPart(name: String): Boolean {
        val lower = name.lowercase()
        if (ARCHIVE_SUFFIXES.any { lower.endsWith(it) }) return true
        val g = keyOf(name).group
        return g.startsWith("num:") || g.startsWith("rar:") || g.startsWith("zip:")
    }

    // 只在标记前确实是压缩包或卷号时忽略它。读取、分享和删除仍使用原始文件名和 URI。
    private fun logicalName(name: String): String {
        val candidate = name.replaceFirst(DELETE_MARKER, "")
        return if (candidate != name && isArchiveOrPart(candidate)) candidate else name
    }

    internal fun groupKey(name: String): String = keyOf(logicalName(name)).group

    private fun sevenFamily(key: Key): String? {
        if (!key.group.startsWith("num:")) return null
        val base = key.display.replaceFirst(COPY_NUMBERS, "").lowercase()
        return if (base.endsWith(".7z")) "seven:$base" else null
    }

    internal fun sevenFamily(name: String): String? = sevenFamily(keyOf(logicalName(name)))

    /** 夸克对已存在的各卷分别编号，例如 .7z(3).001 和 .7z(4).002。 */
    internal fun mixedSevenKey(names: List<String>): String? {
        if (names.size < 2) return null
        val family = sevenFamily(names.first()) ?: return null
        val first = groupKey(names.first())
        return family.takeIf { names.any { groupKey(it) != first } && names.all { sevenFamily(it) == family } }
    }

    /** 单独的 .rar 或 .zip 也可能是尚未下齐的旧式分卷。 */
    internal fun retryVolumeKey(firstName: String): String? {
        val key = keyOf(logicalName(firstName)).group
        return key.takeUnless { it.startsWith("single:") }
    }

    fun isArchiveName(name: String): Boolean = isArchiveOrPart(logicalName(name))

    /** 分组结果（纯文件名，不含 Uri，便于在 JVM 单元测试中直接验证） */
    data class VolumeGroup(
        val displayName: String,
        val format: ArchiveFormat,
        val names: List<String>,
        val volumeIssue: String? = null
    )

    /** 在按卷号排好序的组内检查，避免缺卷或同一卷被拼接两次。无法仅凭文件名判断末卷是否缺失。 */
    private fun volumeIssue(keys: List<Key>, format: ArchiveFormat): String? {
        val first = keys.first()
        val kind = first.group.substringBefore(':')
        // 单个未知后缀（如 报告.2024）仍允许按内容识别。
        if (keys.size == 1 && format == ArchiveFormat.UNKNOWN) return null
        val width = keys.firstOrNull { it.numberWidth > 0 }?.numberWidth ?: 0
        fun label(n: Int): String {
            fun digits(i: Int) = i.toString().padStart(width, '0')
            return when (kind) {
                "part" -> ".part${digits(n)}.rar"
                "rar" -> if (n == 0) ".rar" else ".r${digits(n - 1)}"
                "zip" -> if (n == Int.MAX_VALUE) ".zip" else ".z${digits(n)}"
                else -> ".${digits(n)}"
            }
        }
        var expected = when (kind) {
            "rar" -> 0 // 主卷 .rar 占第 0 位，下一卷为 .r00
            "zip" -> 1
            else -> if (first.order == 0) 0 else 1
        }
        for ((index, key) in keys.withIndex()) {
            if (index > 0 && key.order == keys[index - 1].order) {
                val item = if (width > 0) "分卷 ${label(key.order)}" else "文件"
                return "${item}重复，请把不同副本分开放置"
            }
            if (kind == "zip" && key.order == Int.MAX_VALUE) continue
            if (key.order != expected) {
                return "缺少分卷 ${label(expected)}，请将同组分卷放在一起"
            }
            expected++
        }
        if (kind == "zip" && keys.last().order != Int.MAX_VALUE) {
            return "缺少分卷 .zip，请将最后一卷放在一起"
        }
        return null
    }

    private fun <T> groupInternal(
        items: List<T>,
        nameOf: (T) -> String
    ): List<Pair<VolumeGroup, List<T>>> {
        val map = LinkedHashMap<String, MutableList<Pair<T, Key>>>()
        items.forEach { item ->
            val k = keyOf(logicalName(nameOf(item)))
            map.getOrPut(k.group) { mutableListOf() }.add(item to k)
        }
        // 仅当同目录同主名下每个卷号都唯一、从 001 连续，且没有已配对的完整候选时合组。
        // 分卷号、原始 URI 和文件名均保留。监听还会验证 7z 声明的长度和下一头部 CRC。
        val families = map.values.filter { sevenFamily(it.first().second) != null }
            .groupBy { sevenFamily(it.first().second) }
        for (sets in families.values) {
            if (sets.size < 2) continue
            val parts = sets.flatten().sortedBy { it.second.order }
            if (parts.withIndex().any { (index, part) -> part.second.order != index + 1 }) continue
            if (sets.any { set -> set.size > 1 && set.any { it.second.order == 1 } &&
                    volumeIssue(set.map { it.second }.sortedBy { it.order }, ArchiveFormat.SEVEN_Z) == null }) continue
            for (set in sets) map.remove(set.first().second.group)
            map[parts.first().second.group] = parts.toMutableList()
        }
        return map.values.map { pairs ->
            val sorted = pairs.sortedWith(compareBy({ it.second.order }, { nameOf(it.first).lowercase() }))
            val displayName = sorted.first().second.display
            val format = formatFromName(displayName)
            val group = VolumeGroup(
                displayName = displayName,
                format = format,
                names = sorted.map { nameOf(it.first) },
                volumeIssue = volumeIssue(sorted.map { it.second }, format)
            )
            group to sorted.map { it.first }
        }.sortedBy { it.first.displayName.lowercase() }
    }

    /** 按文件名分组排序（纯逻辑，不依赖 Android Uri） */
    fun groupNames(names: List<String>): List<VolumeGroup> =
        groupInternal(names) { it }.map { it.first }

    /** 把目录里的文件按分卷组聚合成压缩包列表，卷内按正确顺序排列 */
    fun groupFiles(files: List<ArchiveFile>): List<ArchiveFile> {
        return groupInternal(files) { it.name }.map { (group, members) ->
            val volumes = members.mapIndexed { i, f ->
                VolumePart(name = f.name, uri = f.uri, index = i)
            }
            ArchiveFile(
                name = group.displayName,
                uri = volumes.first().uri,
                size = members.sumOf { it.size },
                format = if (group.format == ArchiveFormat.UNKNOWN && members.size == 1) members.first().format else group.format,
                volumes = volumes,
                volumeIssue = group.volumeIssue
            )
        }
    }

    fun formatFromName(name: String): ArchiveFormat {
        // 下载器可能在扩展名和卷号之间加入 (1)(1)。分组时保留编号，只在判断格式时跳过。
        val l = keyOf(logicalName(name)).display.replaceFirst(COPY_NUMBERS, "").lowercase()
        return when {
            l.endsWith(".zip") || l.endsWith(".z01") -> ArchiveFormat.ZIP
            l.endsWith(".rar") -> ArchiveFormat.RAR
            l.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            l.endsWith(".tar") -> ArchiveFormat.TAR
            l.endsWith(".gz") || l.endsWith(".tgz") -> ArchiveFormat.GZIP
            l.endsWith(".bz2") || l.endsWith(".tbz2") -> ArchiveFormat.BZIP2
            l.endsWith(".xz") || l.endsWith(".txz") -> ArchiveFormat.XZ
            else -> ArchiveFormat.UNKNOWN
        }
    }

    /** 单文件压缩流没有内部文件名。保留原有文档后缀，避免解出的数据丢失扩展名。 */
    internal fun streamFileName(name: String): String =
        if (DOCUMENT_SUFFIXES.any { name.endsWith(it, true) }) name else baseName(name)

    /** 去掉压缩包后缀，用于生成输出文件夹名 */
    fun baseName(name: String): String {
        val display = keyOf(logicalName(name)).display
        val plain = display.replaceFirst(COPY_NUMBERS, "")
        val suffix = OUTPUT_SUFFIXES.firstOrNull { plain.endsWith(it, ignoreCase = true) }
            ?: return display
        return display.removeRange(plain.length - suffix.length, plain.length).ifBlank { name }
    }
}
