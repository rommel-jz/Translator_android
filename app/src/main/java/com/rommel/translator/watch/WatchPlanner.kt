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
    val parentDocId: String? = null,
    val keepFiles: Boolean = false
)

internal data class WatchMark(val firstSeen: Long, val handled: Boolean, val keepFiles: Boolean = false)
internal data class WatchScan(
    val groups: List<WatchGroup>, val waiting: String?,
    val pendingParts: Map<String, List<WatchFile>> = emptyMap()
)
internal class WatchLimitExceeded(message: String) : Exception(message)
internal class WatchDownloadPending : IllegalStateException("等待下载完成")

/** 首次扫描只能看见目录快照。仅在同一层确实还有写入时，补查中途开启监听前一小时的包。 */
internal class WatchCatchUp {
    private var last: Map<String, String>? = null
    private var pending = emptyMap<String, List<WatchFile>>()
    private val active = mutableSetOf<String?>()

    fun observe(scan: WatchScan): Set<String> {
        val groups = scan.groups
        val current = HashMap<String, String>(groups.size)
        val changed = hashSetOf<String>()
        if (active.isNotEmpty()) active.retainAll(groups.mapTo(hashSetOf()) { it.parentDocId })
        // 临时文件和缺卷组不参与解压，但它们的变化也是同目录正在下载的证据。
        if (last != null) for ((parent, parts) in scan.pendingParts) {
            if (parts != pending[parent]) active.add(parent)
        }
        pending = scan.pendingParts
        for (group in groups) {
            val key = group.parts.first().id
            val previous = last?.get(key)
            if (last != null && previous != group.fingerprint) {
                if (previous != null) changed.add(group.fingerprint)
                active.add(group.parentDocId)
            }
            current[key] = group.fingerprint
        }
        last = current
        return changed
    }

    fun recent(group: WatchGroup, mark: WatchMark, now: Long): Boolean {
        // 已经排过队或从历史恢复的记录 firstSeen 为 0，不能再次解压。
        if (!mark.handled || mark.firstSeen <= 0 || now - mark.firstSeen !in 0L..3_600_000L) return false
        val modified = group.parts.maxOf { it.modified }
        return modified > 0 && mark.firstSeen - modified in 0L..3_600_000L
    }

    fun downloading(group: WatchGroup) = group.parentDocId in active
}

/** 每轮只汇总进度。各包的稳定时间由所在目录的清单独立保存，队列占用只阻止提交。 */
internal class WatchRound {
    private var pending: String? = null
    private var checking = 0
    private var ready = 0
    private var recheckSoon = false
    private val reasons = linkedMapOf<String, String>()
    fun details() = listOfNotNull(pending) + reasons.values
    private fun note(group: WatchGroup, reason: String) {
        if (reasons.size < 12 || group.fingerprint in reasons)
            reasons[group.fingerprint] = "${group.name} · $reason"
    }

    fun candidates(
        scan: WatchScan, ledger: WatchLedger, scope: String, now: Long, busy: Boolean,
        catchUp: WatchCatchUp? = null, cleanupSince: Long = 0, checkRecent: Boolean = false,
        verified: (WatchGroup) -> Boolean = { false }
    ): List<WatchGroup> {
        if (pending == null) pending = scan.waiting
        val marks = ledger.observe(scan.groups, now, scope)
        val changed = catchUp?.observe(scan).orEmpty()
        val candidates = mutableListOf<WatchGroup>()
        for (group in scan.groups) {
            val mark = marks.getValue(group.fingerprint)
            val age = now - mark.firstSeen
            val supported = group.format == ArchiveFormat.ZIP || group.format == ArchiveFormat.SEVEN_Z
            if (mark.handled) {
                if (!supported || catchUp == null || !catchUp.recent(group, mark, now)) continue
                if (age < 5_000L) recheckSoon = true
                if (!checkRecent && !catchUp.downloading(group)) {
                    note(group, "开启监听时已存在")
                    continue
                }
            }
            // 先独立观察两次，再核对 ZIP 中央目录或 7z 下一头部。无法确认的格式保留常规等待。
            val early = supported && age >= 5_000L && !busy && candidates.size < 32 &&
                (mark.handled || !WatchPlanner.ready(mark, now)) && verified(group)
            if (early || WatchPlanner.ready(mark, now)) {
                ready++
                note(group, if (busy) "已稳定，等待当前任务" else if (mark.handled) "补查完成，保留原件" else "可解压")
                val existing = mark.handled || mark.keepFiles || cleanupSince > 0 && mark.firstSeen <= cleanupSince
                if (!busy) candidates += if (existing) group.copy(keepFiles = true) else group
            } else if (!mark.handled || age < 5_000L) {
                checking++
                val delay = if (supported && age < 5_000L) 5_000L else WatchPlanner.STABLE_MS
                if (delay == 5_000L) recheckSoon = true
                note(group, if (group.fingerprint in changed) "文件仍在变化"
                    else "约 ${((delay - age + 999) / 1000).coerceAtLeast(1)} 秒后复核")
            } else note(group, "补查未确认完整，已保留")
        }
        // 每批有数量上限，持续下载时新到的同目录文件不能凭名称反复排到旧包前面。
        return candidates.sortedBy { marks.getValue(it.fingerprint).firstSeen }
    }

    fun handled(count: Int) { ready -= count }

    fun waitForVolumes(group: WatchGroup) {
        val reason = if (group.parts.size == 1) "等待文件写完或补卷" else "等待其他分卷或写入完成"
        if (pending == null) {
            pending = "$reason · ${group.name}"
            reasons.remove(group.fingerprint)
        } else note(group, reason)
        ready--
    }

    fun pollInterval(busy: Boolean): Long =
        if (recheckSoon) 5_000L else if (busy || pending != null || checking > 0 || ready > 0) 8_000L else 15_000L

    fun status(busy: Boolean, folders: Int): String = when {
        ready > 0 && busy -> "$ready 组已稳定，当前操作结束后处理"
        ready > 0 -> "$ready 组已稳定，等待处理"
        checking > 0 -> "正在核对 $checking 组下载 · 各包单独处理"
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
    const val STABLE_MS = 30_000L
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

    fun matchesKey(name: String, key: String): Boolean = if (key.startsWith("seven:"))
        VolumeResolver.sevenFamily(originalName(name, temporary.find(name))) == key else groupKey(name) == key

    /** 单包可以用入队名。数字切片和 partNN.rar 的显示名没有卷号，需要用仍可核对的原卷名。 */
    private fun queuedKey(name: String, sources: List<WatchFile>, volumeCount: Int): String? {
        if (volumeCount == 1) return groupKey(name)
        val group = VolumeResolver.groupNames(sources.map { it.name }).singleOrNull() ?: return null
        if (!group.displayName.equals(name, true)) return null
        return VolumeResolver.mixedSevenKey(group.names) ?: VolumeResolver.retryVolumeKey(group.names.first())
    }

    /** 下载途中来源快照可能为空或过时。只在首次写入前，优先看原目录中同组的下载标记。 */
    inline fun verifyQueued(
        name: String, sources: List<WatchFile>, volumeCount: Int, expected: String?,
        allowWaiting: Boolean, checkGroup: Boolean = true, readGroup: (String) -> List<WatchFile>
    ) {
        val matches = sources.isNotEmpty() && sources.size == volumeCount && fingerprint(sources) == expected
        val key = when {
            !checkGroup -> null
            matches -> VolumeResolver.mixedSevenKey(sources.map { it.name }) ?: groupKey(sources.first().name)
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
        val pendingParts = mutableMapOf<String, List<WatchFile>>()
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
            var incomplete = false
            val groups = groups(files, parent) {
                incomplete = true
                if (waiting == null) waiting = it
            }
            if (incomplete) {
                val grouped = groups.flatMapTo(hashSetOf()) { group -> group.parts.map { it.id } }
                pendingParts[parent] = files.filter { it.id !in grouped &&
                    (temporary.containsMatchIn(it.name) || VolumeResolver.isArchiveName(it.name) ||
                        VolumeResolver.isProbeCandidate(it.name)) }.sortedBy { it.id }
            }
            result += groups
        }
        return WatchScan(result, waiting, pendingParts)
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
        scopeChanged: Boolean = false,
        upgrade: Boolean = false
    ): Map<String, WatchMark> = groups.associate { group ->
        val old = previous?.get(group.fingerprint)
        val mark = when {
            // 旧版无法识别错号分卷，首次升级扫描中已有的这类包照常解压，保留原件。
            // 后续下载可能沿用远端的修改时间，不能据此判定为旧包。
            old == null -> WatchMark(now, handled = previous == null || scopeChanged,
                keepFiles = upgrade && VolumeResolver.mixedSevenKey(group.parts.map { it.name }) != null)
            !old.handled && now < old.firstSeen -> old.copy(firstSeen = now)
            else -> old
        }
        group.fingerprint to mark
    }

    fun ready(mark: WatchMark, now: Long): Boolean = !mark.handled && now - mark.firstSeen >= STABLE_MS
}
