package com.rommel.translator.watch

import org.junit.Assert.*
import org.junit.Test

class WatchRulesTest {
    private val folder = WatchFolder("tree/A", "A", "original")
    private val other = WatchFolder("tree/B", "B", "other")
    private val config = WatchConfig(true, listOf(folder, other), useDefault = true, includeSubfolders = true)

    @Test fun `旧配置无覆盖项 保存后显式关闭仍有效 以字符串伪装的清理许可无效`() {
        assertEquals(WatchRules(allowCleanup = false), WatchRules.read { null })
        val stored = mapOf("useDefault" to false, "recursive" to true, "install" to false,
            "notifyOnly" to false, "allowCleanup" to true)
        assertEquals(WatchRules(false, true, install = false, allowCleanup = true), WatchRules.read(stored::get))
        assertFalse(WatchRules.read { if (it == "allowCleanup") "true" else null }.allowCleanup)
        assertFalse(WatchRules.read { true }.allowCleanup)
    }

    @Test fun `升级时只有旧版未设置的默认值转为跟随 清理例外和仅提醒不变`() {
        val legacy = mapOf("allowCleanup" to false, "cleanupSince" to 0, "notifyOnly" to false)
        fun rules(vararg overrides: Pair<String, Any>) = WatchRules.read((legacy + overrides)::get)
        assertTrue(rules().allowCleanup)
        assertTrue(WatchRules.read((legacy - "cleanupSince")::get).allowCleanup)
        assertTrue(rules("cleanupSince" to 0L).allowCleanup)
        assertFalse(rules("cleanupSince" to 100L).allowCleanup)
        assertFalse(rules("keepDownloads" to true).allowCleanup)
        assertFalse(rules("notifyOnly" to true).allowCleanup)
        assertFalse(rules("cleanupSince" to "0").allowCleanup)
    }

    @Test fun `新目录继承全局清理 不再要求第二次开启`() {
        assertTrue(config.recursive(folder))
        assertTrue(config.defaultOutput(folder))
        assertTrue(config.allowInstall(folder.token, true))
        assertFalse(config.allowInstall(folder.token, false))
        assertTrue(config.allowCleanup(folder.token))
        assertTrue(config.allowCleanup(null))
        assertFalse(config.allowInstall(null, false))
    }

    @Test fun `一个目录可独立使用原目录 仅扫描本层 关闭安装 另一目录不变`() {
        val first = folder.copy(rules = WatchRules(false, false, install = false))
        val next = config.copy(folders = listOf(first, other)).prepared(config)
        val updated = next.folders.first()
        assertFalse(next.defaultOutput(updated))
        assertFalse(next.recursive(updated))
        assertFalse(next.allowInstall(updated.token, true))
        assertTrue(next.allowInstall(other.token, true))
        assertTrue(next.defaultOutput(other))
        assertTrue(next.recursive(other))
        assertEquals(folder.ledgerId, updated.ledgerId)
        assertNotEquals(folder.token, updated.token)
        assertEquals(other, next.folders.last())
    }

    @Test fun `仅提醒不能排队安装或清理 切换处理方式时重建本目录基线`() {
        val reminder = folder.copy(rules = WatchRules(notifyOnly = true, install = true, allowCleanup = true))
        val next = config.copy(folders = listOf(reminder, other)).prepared(config)
        val first = next.folders.first()
        assertNull(next.extractionFolder(first.token))
        assertFalse(next.allowInstall(first.token, true))
        assertFalse(next.allowCleanup(first.token))
        assertNotEquals(folder.epoch, first.epoch)
        assertEquals(other, next.folders.last())
        val resumed = next.copy(folders = listOf(first.copy(rules = WatchRules()), other)).prepared(next)
        assertNotEquals(first.token, resumed.folders.first().token)
        assertNull(resumed.extractionFolder(first.token))
    }

    @Test fun `显式启用清理只影响新文件 关闭后旧安装回执也不能继续清理`() {
        val protectedBefore = folder.copy(rules = WatchRules(allowCleanup = false))
        val before = config.copy(folders = listOf(protectedBefore, other))
        val optedIn = folder.copy(rules = WatchRules(install = true, allowCleanup = true))
        val active = before.copy(folders = listOf(optedIn, other)).prepared(before)
        val first = active.folders.first()
        assertEquals(folder.ledgerId, first.ledgerId)
        assertEquals(folder.epoch, first.epoch)
        assertTrue(first.cleanupSince > 0)
        assertTrue(active.allowInstall(first.token, false))
        assertTrue(active.allowCleanup(first.token))
        assertFalse(active.allowCleanup(folder.token))
        assertTrue(active.allowCleanup(other.token))
        assertFalse(active.copy(enabled = false).allowCleanup(first.token))
        val protected = first.copy(rules = first.rules.copy(allowCleanup = false))
        val changed = active.copy(folders = listOf(protected, other)).prepared(active)
        assertFalse(changed.allowCleanup(first.token))
        assertFalse(changed.allowCleanup(changed.folders.first().token))
        assertFalse(changed.allowInstall(first.token, true))
    }

    @Test fun `重新启用全部重新登记 新增独立子树令原递归队列失效但沿用旧记录`() {
        val resumed = config.prepared(config.copy(enabled = false))
        assertTrue(resumed.folders.all { it.epoch.isNotEmpty() })
        assertEquals(folder.ledgerId, resumed.folders.first().ledgerId)
        val child = WatchFolder("tree/A/child", "child", "child")
        val nested = config.copy(folders = config.folders + child).prepared(config)
        assertNull(nested.extractionFolder(folder.token))
        assertEquals(folder.ledgerId, nested.folders.first().ledgerId)
    }

    @Test fun `历史自动清理来源未知时只允许用户明确重试`() {
        assertFalse(config.allowRegisteredCleanup(null, manualRetry = false))
        assertTrue(config.allowRegisteredCleanup(null, manualRetry = true))
        assertTrue(config.allowRegisteredCleanup("", manualRetry = false))
        assertFalse(config.allowRegisteredCleanup("revoked", manualRetry = true))
        assertTrue(config.allowRegisteredCleanup(folder.token, manualRetry = false))
        assertFalse(config.copy(enabled = false).allowRegisteredCleanup(folder.token, manualRetry = false))
    }

    @Test fun `撤销子目录的单独保护前提示父目录自动清理可能生效`() {
        val parent = folder.copy(uri = "content://disk/tree/parent", rules = WatchRules(allowCleanup = true))
        val child = other.copy(uri = "content://disk/tree/download", rules = WatchRules(notifyOnly = true))
        val before = config.copy(folders = listOf(parent, child))
        val after = before.copy(folders = listOf(parent))
        assertTrue(after.needsCleanupConsent(before))
        assertFalse(after.copy(includeSubfolders = false).needsCleanupConsent(before))
        assertFalse(before.needsCleanupConsent(before))
        assertFalse(before.copy(enabled = false).needsCleanupConsent(before))
    }
}
