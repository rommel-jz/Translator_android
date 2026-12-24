package com.rommel.translator.archive

import android.net.Uri

// 解码器的字典不应占满整个应用堆，给界面、目录和流缓冲区保留至少四分之一的预算。
internal val decoderMemoryLimitKiB =
    (Runtime.getRuntime().maxMemory() / 4096 * 3).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

internal fun Throwable.isDecoderMemoryLimit(): Boolean = generateSequence(this) { it.cause }.any {
    it is org.apache.commons.compress.MemoryLimitException || it is org.tukaani.xz.MemoryLimitException
}

internal class ArchivePasswordRequired(cause: Throwable? = null) :
    java.io.IOException("压缩包已加密，请输入密码", cause)

/** 由解码器确认加密。文件名、CRC 错误和缺卷提示里的文字都不能触发输入框。 */
internal fun Throwable.needsArchivePassword(): Boolean = !isDecoderMemoryLimit() &&
    generateSequence(this) { it.cause }.any {
        it is ArchivePasswordRequired || it is org.apache.commons.compress.PasswordRequiredException ||
            it is net.lingala.zip4j.exception.ZipException &&
            it.type == net.lingala.zip4j.exception.ZipException.Type.WRONG_PASSWORD
    }

/** 解压引擎实际识别的压缩格式（最终以文件头嗅探为准） */
enum class ArchiveFormat(val label: String) {
    ZIP("ZIP"),
    SEVEN_Z("7Z"),
    RAR("RAR"),
    TAR("TAR"),
    GZIP("GZ"),
    BZIP2("BZ2"),
    XZ("XZ"),
    UNKNOWN("未知格式")
}

/** 单个分卷 */
data class VolumePart(
    val name: String,
    val uri: Uri,
    val index: Int
)

/** 目录中的一个压缩包（分卷已合并为一项） */
data class ArchiveFile(
    val name: String,
    val uri: Uri,
    val size: Long,
    val format: ArchiveFormat,
    val volumes: List<VolumePart> = emptyList(),
    val volumeIssue: String? = null
) {
    val isMultiVolume: Boolean get() = volumes.size > 1
    /** 分卷 zip（.z01+.zip）需要按顺序拼接：第一分卷是显示名的来源 */
    val volumeCount: Int get() = volumes.size.coerceAtLeast(1)
}

/** 解压任务参数 */
data class ExtractRequest(
    val archiveName: String,
    val format: ArchiveFormat,
    val volumeUris: List<Uri>,   // 按顺序排列的全部卷（非分卷只有一项）
    val password: String?,
    val outputTreeUri: Uri,
    val outputFolderName: String,
    /** 输出父文件夹（SAF 目录树内部的子文件夹 docId）；为空表示输出到目录树根目录 */
    val outputParentDocId: String? = null,
    val allowAutoInstall: Boolean = true,
    val watchToken: String? = null,
    val watchFingerprint: String? = null,
    val watchParentDocId: String? = null,
    /** 仅首页、文件页从授权目录选择的分卷允许手动重试时补卷。 */
    val manualVolumeKey: String? = null,
    /** 非空表示按预览目录提取，禁止自动删除源卷。 */
    val selected: List<PreviewEntry>? = null,
    /** 文件页入队快照。空串表示元数据不足，只能解压，不能自动清理。旧任务没有此字段。 */
    val manualFingerprint: String? = null,
    /** 中途开启监听或放宽清理权限时已经存在的包只解压，不能追溯自动删除。 */
    val watchKeepFiles: Boolean = false
)

data class FailedExtraction(val request: ExtractRequest, val needsPassword: Boolean)

/** 后台解压进度状态（界面与服务共享） */
data class ExtractState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val done: Boolean = false,
    val error: String? = null,
    val percent: Int = 0,
    val stage: String = "",
    val currentFile: String = "",
    val transferText: String = "",
    val outputFolderName: String = "",
    val outputTreeUri: Uri? = null,
    val outputUri: Uri? = null,
    val archiveName: String = "",
    /** 仅完整解压且已核对输出时，保留尚未删除的原包快照。 */
    val sourceDeletePlan: SourceDeletePlan? = null,
    val batchIndex: Int = 0,
    val batchTotal: Int = 0,
    val batchSummary: String = "",
    val failures: List<FailedExtraction> = emptyList(),
    val apks: List<ExtractedApk> = emptyList(),
    val apkCount: Int = 0,
    val autoInstallPending: Boolean = false,
    val watchToken: String? = null
) {
    /** 队列保存和服务启动期间已占用入口，直到 TaskQueue.open 发布批次数量后才能响应操作。 */
    val canControl get() = running && batchTotal > 0
}

data class ExtractedApk(
    val uri: String, val name: String, val size: Long, val modified: Long,
    val folder: String, val rootUri: String, val keepReason: String = ""
)

/** 进度已落盘、通知发出前进程退出。只还原状态，不能重放安装或清理。 */
internal fun BatchProgress.restoredSingleState(name: String): ExtractState {
    require(completed == 1)
    return when {
        passwordCount > 0 -> ExtractState(stage = "等待输入密码", archiveName = name)
        waitingAt(0) -> ExtractState(stage = "等待下载完成", archiveName = name,
            batchSummary = "文件稳定后将自动重新检查")
        cancelled > 0 -> ExtractState(stage = "已取消", archiveName = name)
        failed > 0 -> ExtractState(stage = "解压失败", archiveName = name,
            error = details.firstOrNull() ?: "上次解压未成功，请检查原包")
        else -> ExtractState(done = true, percent = 100, archiveName = name,
            stage = if (partial > 0) "部分解压完成，已保留原包" else "解压完成，请查看最近解压")
    }
}

/** 两个同名压缩包可能来自不同目录，按发布的实际目录移除对应快捷入口。 */
internal fun ExtractState.afterOutputCleanup(root: String): ExtractState {
    if (running) return this
    if (batchTotal <= 1 && outputUri?.toString() == root) return ExtractState()
    val remaining = apks.filterNot { it.rootUri == root }
    if (remaining.size == apks.size) return this
    return copy(
        apks = remaining, apkCount = (apkCount - (apks.size - remaining.size)).coerceAtLeast(0),
        autoInstallPending = false
    )
}
