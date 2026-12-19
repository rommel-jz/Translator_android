package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.VolumeResolver
import java.security.MessageDigest

internal data class WatchFile(val id: String, val name: String, val size: Long, val modified: Long)

internal data class WatchGroup(
    val name: String,
    val format: ArchiveFormat,
    val parts: List<WatchFile>,
    val fingerprint: String
)

internal data class WatchMark(val firstSeen: Long, val handled: Boolean)

/** 仅比较一个目录的元数据。等候期间不打开文件，也不保留上轮的文件列表。 */
internal object WatchPlanner {
    private const val STABLE_MS = 30_000L
    private const val HEX = "0123456789abcdef"
    private val temporary = Regex(
        """\.(?:crdownload|part|partial|tmp|temp|aria2|download|downloading|quarkdownloading|baiduyun\.p\.downloading|td(?:\.cfg)?|xltd|!qb)$""",
        RegexOption.IGNORE_CASE
    )

    private fun originalName(name: String, pending: MatchResult?) =
        if (pending == null) name else name.take(pending.range.first).removePrefix(".")

    fun groupKey(name: String): String = VolumeResolver.groupKey(originalName(name, temporary.find(name)))

    fun groups(files: List<WatchFile>): List<WatchGroup> {
        val byName = HashMap<String, WatchFile>()
        for (file in files) {
            val pending = temporary.find(file.name)
            val name = originalName(file.name, pending)
            if (name.isBlank() || name.startsWith('.') || '/' in name || '\\' in name) continue
            if (!VolumeResolver.isProbeCandidate(name) && !VolumeResolver.isArchiveName(name)) continue
            val key = name.lowercase()
            // 临时文件也占住对应的卷号。若 .003.tmp 仍在下载，不能先提交 .001 和 .002。
            byName[key] = if (pending != null || file.id.isBlank() || key in byName) {
                file.copy(name = name, size = 0)
            } else file
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val result = mutableListOf<WatchGroup>()
        val archiveNames = mutableListOf<String>()
        for (file in byName.values) {
            // 图片、视频等普通候选无需经过分卷排序，稳定后再由调用方探测内容。
            if (VolumeResolver.isProbeCandidate(file.name)) {
                if (file.size <= 0) continue
                val parts = listOf(file)
                result += WatchGroup(file.name, ArchiveFormat.UNKNOWN, parts, fingerprint(parts, digest))
            } else archiveNames += file.name
        }
        for (group in VolumeResolver.groupNames(archiveNames)) {
            if (group.volumeIssue != null) continue
            val names = group.names
            if (names.size == 1 && VolumeResolver.isVolumePart(names.first())) continue
            val parts = names.map { byName.getValue(it.lowercase()) }
            if (parts.any { it.size <= 0 }) continue
            if (parts.size > 1 && parts.distinctBy { it.id }.size != parts.size) continue
            result += WatchGroup(group.displayName, group.format, parts, fingerprint(parts, digest))
        }
        return result
    }

    /** 用文档 ID 和原始名称区分副本，按固定顺序写入，手动解压与目录扫描可直接比较。 */
    fun fingerprint(parts: List<WatchFile>): String = fingerprint(parts, MessageDigest.getInstance("SHA-256"))

    private fun fingerprint(parts: List<WatchFile>, digest: MessageDigest): String {
        val ordered = if (parts.size <= 1) parts else parts.sortedWith(
            compareBy(WatchFile::id, WatchFile::name, WatchFile::size, WatchFile::modified)
        )
        for ((id, name, size, modified) in ordered) {
            digest.update("${id.length}:$id${name.length}:$name$size,$modified;".toByteArray())
        }
        return buildString(64) {
            for (byte in digest.digest()) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 15])
            }
        }
    }

    /** null 表示第一次登记，已有文件只建基线。空表表示已登记的目录原先没有候选。 */
    fun observe(
        previous: Map<String, WatchMark>?,
        groups: List<WatchGroup>,
        now: Long
    ): Map<String, WatchMark> = groups.associate { group ->
        val old = previous?.get(group.fingerprint)
        val mark = when {
            old == null -> WatchMark(now, handled = previous == null)
            !old.handled && now < old.firstSeen -> WatchMark(now, handled = false)
            else -> old
        }
        group.fingerprint to mark
    }

    fun ready(mark: WatchMark, now: Long): Boolean = !mark.handled && now - mark.firstSeen >= STABLE_MS
}
