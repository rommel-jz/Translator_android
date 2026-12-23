package com.rommel.translator.watch

import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.VolumeResolver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

internal data class WatchFile(val id: String, val name: String, val size: Long, val modified: Long)

internal data class WatchGroup(
    val name: String,
    val format: ArchiveFormat,
    val parts: List<WatchFile>,
    val fingerprint: String,
    val parentDocId: String? = null
)

internal data class WatchMark(val firstSeen: Long, val handled: Boolean)
internal data class WatchScan(val groups: List<WatchGroup>, val waiting: String?)
internal class WatchLimitExceeded(message: String) : Exception(message)
internal class WatchDownloadPending : IllegalStateException("等待下载完成")

/** 每轮只汇总进度。各包的稳定时间由所在目录的清单独立保存，队列占用只阻止提交。 */
internal class WatchRound {
    private var pending: String? = null
    private var checking = 0
    private var ready = 0

    fun candidates(
        scan: WatchScan, ledger: WatchLedger, scope: String, now: Long, busy: Boolean
    ): List<WatchGroup> {
        if (pending == null) pending = scan.waiting
        val marks = ledger.observe(scan.groups, now, scope)
        val candidates = mutableListOf<WatchGroup>()
        for (group in scan.groups) {
            val mark = marks.getValue(group.fingerprint)
            if (mark.handled) continue
            if (WatchPlanner.ready(mark, now)) {
                ready++
                if (!busy) candidates += group
            } else checking++
        }
        // 每批有数量上限，持续下载时新到的同目录文件不能凭名称反复排到旧包前面。
        return candidates.sortedBy { marks.getValue(it.fingerprint).firstSeen }
    }

    fun handled(count: Int) { ready -= count }

    fun waitForVolumes(group: WatchGroup) {
        if (pending == null) pending = "等待其他分卷 · ${group.name}"
        ready--
    }

    fun pollInterval(busy: Boolean): Long =
        if (busy || pending != null || checking > 0 || ready > 0) 10_000L else 30_000L

    fun status(busy: Boolean, folders: Int): String = when {
        ready > 0 && busy -> "$ready 组已稳定，当前操作结束后处理"
        ready > 0 -> "$ready 组已稳定，等待处理"
        checking > 0 -> "正在分别核对 $checking 组下载，稳定后依次处理"
        else -> pending ?: "监听 $folders 个文件夹 · 等待新下载"
    }
}

/** 写入或核对本机新建的 ZIP 时只排除该文档，其他目录和文件仍正常监听。 */
internal object ManualZipOutputs {
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String?, String>>()

    suspend fun <T> writing(authority: String?, id: String, write: suspend () -> T): T {
        val key = authority to id
        check(active.add(key)) { "压缩包正在写入" }
        try {
            return write()
        } finally {
            active.remove(key)
        }
    }

    fun contains(authority: String?, group: WatchGroup) =
        group.parts.any { (authority to it.id) in active }
}

/** 只比较元数据，等候期间不打开文件，也不保留上轮的文件列表。 */
internal object WatchPlanner {
    private const val STABLE_MS = 30_000L
    private const val HEX = "0123456789abcdef"
    const val MAX_DEPTH = 3
    const val MAX_DIRECTORIES = 128
    private val extracted = Regex("""_extracted(?: *\(\d+\))*$""", RegexOption.IGNORE_CASE)
    private val temporary = Regex(
        """\.(?:crdownload|part|partial|tmp|temp|aria2|download|downloading|quarkdownloading|baiduyun\.p\.downloading|td(?:\.cfg)?|xltd|!qb)$""",
        RegexOption.IGNORE_CASE
    )

    private fun originalName(name: String, pending: MatchResult?) =
        if (pending == null) name else name.take(pending.range.first).removePrefix(".")

    fun groupKey(name: String): String = VolumeResolver.groupKey(originalName(name, temporary.find(name)))

    /** 单包可以用入队名。数字切片和 partNN.rar 的显示名没有卷号，需要用仍可核对的原卷名。 */
    private fun queuedKey(name: String, sources: List<WatchFile>, volumeCount: Int): String? {
        if (volumeCount == 1) return groupKey(name)
        val group = VolumeResolver.groupNames(sources.map { it.name }).singleOrNull() ?: return null
        if (!group.displayName.equals(name, true)) return null
        return VolumeResolver.retryVolumeKey(group.names.first())
    }

    /** 下载途中来源快照可能为空或过时。只在首次写入前，优先看原目录中同组的下载标记。 */
    inline fun verifyQueued(
        name: String, sources: List<WatchFile>, volumeCount: Int, expected: String?,
        allowWaiting: Boolean, checkGroup: Boolean = true, readGroup: (String) -> List<WatchFile>
    ) {
        val matches = sources.isNotEmpty() && sources.size == volumeCount && fingerprint(sources) == expected
        val key = when {
            !checkGroup -> null
            matches -> groupKey(sources.first().name)
            allowWaiting -> queuedKey(name, sources, volumeCount)
            else -> null
        }
        val files = if (key == null) emptyList() else readGroup(key)
        if (allowWaiting && files.any { it.size <= 0 || temporary.containsMatchIn(it.name) }) {
            throw WatchDownloadPending()
        }
        check(matches) { "下载文件发生变化，将在稳定后重新检查" }
        if (checkGroup) check(groups(files).singleOrNull()?.fingerprint == expected) {
            "分卷有变化或仍在下载，已保留原包"
        }
    }

    /** 手动重试时只补卷，不能用同名新文件顶替已选文档，也不能遗漏未完成的卷。 */
    fun retryVolumeIds(previous: List<String>, files: List<WatchFile>): List<String> {
        val ids = files.mapTo(hashSetOf()) { it.id }
        check(ids.containsAll(previous) && ids.size == files.size) { "原分卷已变化，请重新选择文件" }
        check(files.none { temporary.containsMatchIn(it.name) }) { "请等待分卷下载完成后重试" }
        if (ids.size == previous.size) return previous
        var issue: String? = null
        val group = groups(files) { issue = it }.singleOrNull()
        check(group != null && group.parts.size == files.size) { issue ?: "请检查分卷是否完整或重复" }
        return group.parts.map { it.id }
    }

    /**
     * 目录分别分卷，整棵树共用一次基线。先登记根下的已有文件，之后新建子目录的首批文件
     * 也会正常进入等待。超过限制时不把部分扫描误认为目录中其余文件均已消失。
     */
    suspend fun scan(
        root: String,
        recursive: Boolean,
        excluded: Set<String>,
        read: suspend (String, Int, (String, String) -> Unit) -> List<WatchFile>
    ): WatchScan {
        val pending = ArrayDeque<Pair<String, Int>>()
        val visited = hashSetOf(root)
        val result = mutableListOf<WatchGroup>()
        var remaining = WatchLedger.MAX_FILES
        var waiting: String? = null
        pending.addLast(root to 0)
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (parent, depth) = pending.removeFirst()
            val files = read(parent, remaining) { id, name ->
                if (recursive && depth < MAX_DEPTH && id.isNotBlank() && id !in excluded &&
                    name.isNotBlank() && !name.startsWith('.') && !extracted.containsMatchIn(name) && visited.add(id)
                ) {
                    if (visited.size > MAX_DIRECTORIES) throw WatchLimitExceeded("目录太多")
                    pending.addLast(id to depth + 1)
                }
            }
            remaining -= files.size
            if (remaining < 0) throw WatchLimitExceeded("文件太多")
            result += groups(files, parent) { if (waiting == null) waiting = it }
        }
        return WatchScan(result, waiting)
    }

    fun groups(
        files: List<WatchFile>,
        parentDocId: String? = null,
        onWaiting: (String) -> Unit = {}
    ): List<WatchGroup> {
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
                if (file.size <= 0) {
                    onWaiting("等待下载完成 · ${file.name}")
                    continue
                }
                val parts = listOf(file)
                result += WatchGroup(file.name, ArchiveFormat.UNKNOWN, parts, fingerprint(parts, digest), parentDocId)
            } else archiveNames += file.name
        }
        for (group in VolumeResolver.groupNames(archiveNames)) {
            val issue = group.volumeIssue
            if (issue != null) {
                val reason = issue.substringBefore('，').replace("缺少分卷", "等待分卷")
                onWaiting("$reason · ${group.displayName}")
                continue
            }
            val names = group.names
            val parts = names.map { byName.getValue(it.lowercase()) }
            val unfinished = parts.firstOrNull { it.size <= 0 }
            if (unfinished != null) {
                onWaiting("等待下载完成 · ${unfinished.name}")
                continue
            }
            if (names.size == 1 && VolumeResolver.isVolumePart(names.first())) {
                // 数字后缀也可能只是年份等编号。
                if (group.format != ArchiveFormat.UNKNOWN || names.first().substringAfterLast('.').startsWith("00")) {
                    onWaiting("等待其他分卷 · ${group.displayName}")
                }
                continue
            }
            if (parts.size > 1 && parts.distinctBy { it.id }.size != parts.size) continue
            result += WatchGroup(group.displayName, group.format, parts, fingerprint(parts, digest), parentDocId)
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
        now: Long,
        scopeChanged: Boolean = false
    ): Map<String, WatchMark> = groups.associate { group ->
        val old = previous?.get(group.fingerprint)
        val mark = when {
            old == null -> WatchMark(now, handled = previous == null || scopeChanged)
            !old.handled && now < old.firstSeen -> WatchMark(now, handled = false)
            else -> old
        }
        group.fingerprint to mark
    }

    fun ready(mark: WatchMark, now: Long): Boolean = !mark.handled && now - mark.firstSeen >= STABLE_MS
}
