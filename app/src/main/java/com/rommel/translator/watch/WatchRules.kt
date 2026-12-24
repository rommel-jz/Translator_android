package com.rommel.translator.watch

import java.util.UUID

/** 默认跟随「空间与清理」的两个独立开关。目录规则仍可单独保留文件。 */
internal data class WatchRules(
    val useDefault: Boolean? = null,
    val includeSubfolders: Boolean? = null,
    val notifyOnly: Boolean = false,
    val install: Boolean? = null,
    val allowCleanup: Boolean = true
) {
    companion object {
        // 0.23.3 将未选择的目录写成 false + 0。曾允许再关闭的目录留有授权时间。
        fun legacyDefault(get: (String) -> Any?) = get("allowCleanup") == false &&
            (get("cleanupSince") == null || get("cleanupSince") == 0 || get("cleanupSince") == 0L) &&
            get("keepDownloads") == null && get("notifyOnly") == false

        fun read(get: (String) -> Any?): WatchRules {
            val notifyOnly = get("notifyOnly") == true
            return WatchRules(
                useDefault = get("useDefault") as? Boolean,
                includeSubfolders = get("recursive") as? Boolean,
                notifyOnly = notifyOnly,
                install = get("install") as? Boolean,
                allowCleanup = when (get("keepDownloads")) {
                    true -> false
                    false -> true
                    else -> !notifyOnly && (get("allowCleanup") == true || legacyDefault(get))
                }
            )
        }
    }
}

internal data class WatchFolder(
    val uri: String,
    val name: String,
    val token: String = UUID.randomUUID().toString(),
    val rules: WatchRules = WatchRules(),
    val ledgerId: String = token,
    val epoch: String = "",
    val cleanupSince: Long = 0
)

internal data class WatchConfig(
    val enabled: Boolean = false,
    val folders: List<WatchFolder> = emptyList(),
    val useDefault: Boolean = false,
    val includeSubfolders: Boolean = false
) {
    fun recursive(folder: WatchFolder) = folder.rules.includeSubfolders ?: includeSubfolders
    fun defaultOutput(folder: WatchFolder) = folder.rules.useDefault ?: useDefault

    fun extractionFolder(token: String): WatchFolder? =
        if (enabled) folders.firstOrNull { it.token == token && !it.rules.notifyOnly } else null

    fun allowInstall(token: String?, global: Boolean): Boolean {
        if (token == null) return global
        val folder = extractionFolder(token) ?: return false
        return folder.rules.install ?: global
    }

    fun allowCleanup(token: String?) = token == null || extractionFolder(token)?.rules?.allowCleanup == true

    /** 旧清单没有区分手动和监听任务，不能在收到回执后直接删除。空串明确表示手动任务。 */
    fun allowRegisteredCleanup(origin: String?, manualRetry: Boolean) = when (origin) {
        null -> manualRetry
        "" -> true
        else -> allowCleanup(origin)
    }

    fun needsCleanupConsent(before: WatchConfig): Boolean {
        val current = folders.mapTo(hashSetOf()) { it.uri }
        // SAF 文档 ID 不保证能推断祖先关系。移除同一提供方的单独授权时提示可能扩大的范围。
        val removed = before.folders.filter { it.uri !in current }.map { it.uri.substringBefore("/tree/") }
        return folders.any { folder ->
            val old = before.folders.find { it.uri == folder.uri }
            old != null && !folder.rules.notifyOnly && folder.rules.allowCleanup &&
                (!old.rules.allowCleanup || recursive(folder) &&
                    (!before.recursive(old) || enabled && folder.uri.substringBefore("/tree/") in removed))
        }
    }

    /** 换令牌撤销旧授权。保留处理记录和待解压项，只有重开监听或切换提醒时才重新登记范围。 */
    fun prepared(before: WatchConfig): WatchConfig {
        val previous = before.folders.associateBy { it.uri }
        val rootsChanged = previous.keys != folders.mapTo(hashSetOf()) { it.uri }
        return copy(folders = folders.map { folder ->
            val old = previous[folder.uri]
            val rules = folder.rules
            val granting = rules.allowCleanup && old?.rules?.allowCleanup != true
            val prepared = when {
                enabled && !before.enabled || old != null && old.rules.notifyOnly != rules.notifyOnly ->
                    folder.copy(token = UUID.randomUUID().toString(), epoch = UUID.randomUUID().toString())
                old != null && (old.rules != rules || before.defaultOutput(old) != defaultOutput(folder) ||
                    before.recursive(old) != recursive(folder) || rootsChanged && recursive(folder)) ->
                    folder.copy(token = UUID.randomUUID().toString())
                else -> folder
            }
            if (granting) prepared.copy(cleanupSince = System.currentTimeMillis()) else prepared
        })
    }
}
