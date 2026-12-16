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

    private val ARCHIVE_SUFFIXES = listOf(
        ".tar.gz", ".tar.bz2", ".tar.xz",
        ".zip", ".rar", ".7z", ".tar", ".tgz", ".gz", ".bz2", ".tbz2", ".xz", ".txz",
        ".mp4", ".mkv", ".avi", ".mov", ".webm"
    )

    private val VIDEO_SUFFIXES = listOf(".mp4", ".mkv", ".avi", ".mov", ".webm")

    /** 视频类文件：可能被用来伪装“视频 + 末尾拼接 ZIP”的压缩包 */
    fun isVideoLikeName(name: String): Boolean {
        val lower = name.lowercase()
        return VIDEO_SUFFIXES.any { lower.endsWith(it) }
    }

    private data class Key(val group: String, val display: String, val order: Int)

    private fun keyOf(name: String): Key {
        PART_RAR.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("part:" + base.lowercase(), "$base.rar", n)
        }
        OLD_RAR.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("rar:" + base.lowercase(), "$base.rar", 100 + n)
        }
        SPLIT_Z.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("zip:" + base.lowercase(), "$base.zip", n)
        }
        NUM_EXT.matchEntire(name)?.let { m ->
            val base = m.groupValues[1]
            if (base.isEmpty()) return@let
            val n = m.groupValues[2].toIntOrNull() ?: return@let
            return Key("num:" + base.lowercase(), base, n)
        }
        val lower = name.lowercase()
        if (lower.endsWith(".rar")) {
            val base = name.dropLast(4)
            return Key("rar:" + base.lowercase(), name, 0)
        }
        if (lower.endsWith(".zip")) {
            val base = name.dropLast(4)
            // .zip 是 .z01/.z02 分卷 zip 的最后一卷
            return Key("zip:" + base.lowercase(), name, 99999)
        }
        return Key("single:" + lower, name, 0)
    }

    fun isArchiveName(name: String): Boolean {
        val lower = name.lowercase()
        if (ARCHIVE_SUFFIXES.any { lower.endsWith(it) }) return true
        val g = keyOf(name).group
        return g.startsWith("num:") || g.startsWith("rar:") || g.startsWith("zip:")
    }

    /** 把目录里的文件按分卷组聚合成压缩包列表，卷内按正确顺序排列 */
    fun groupFiles(files: List<ArchiveFile>): List<ArchiveFile> {
        val map = LinkedHashMap<String, MutableList<Pair<ArchiveFile, Key>>>()
        files.forEach { f ->
            val k = keyOf(f.name)
            map.getOrPut(k.group) { mutableListOf() }.add(f to k)
        }
        return map.values.map { items ->
            val sorted = items.sortedWith(compareBy({ it.second.order }, { it.first.name.lowercase() }))
            val displayName = sorted.first().second.display
            val volumes = sorted.mapIndexed { i, (f, _) ->
                VolumePart(name = f.name, uri = f.uri, index = i)
            }
            ArchiveFile(
                name = displayName,
                uri = volumes.first().uri,
                size = sorted.sumOf { it.first.size },
                format = formatFromName(displayName),
                volumes = volumes
            )
        }.sortedBy { it.name.lowercase() }
    }

    fun formatFromName(name: String): ArchiveFormat {
        val l = name.lowercase()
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

    /** 去掉压缩包后缀，用于生成输出文件夹名 */
    fun baseName(name: String): String {
        val lower = name.lowercase()
        for (s in ARCHIVE_SUFFIXES) {
            if (lower.endsWith(s)) {
                val base = name.dropLast(s.length)
                return base.ifBlank { name }
            }
        }
        return name
    }
}
