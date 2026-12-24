package com.rommel.translator.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rommel.translator.AppForegroundState
import com.rommel.translator.ExtractStatus
import com.rommel.translator.IntentExtras
import com.rommel.translator.MainActivity
import com.rommel.translator.R
import com.rommel.translator.archive.ArchiveExtractor
import com.rommel.translator.archive.ArchiveFormat
import com.rommel.translator.archive.ArchivePreparer
import com.rommel.translator.archive.CleanupDocuments
import com.rommel.translator.archive.BatchProgress
import com.rommel.translator.archive.EntrySelection
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.ExtractState
import com.rommel.translator.archive.ExtractedApk
import com.rommel.translator.archive.FailedExtraction
import com.rommel.translator.archive.LocalZip
import com.rommel.translator.archive.ManualCleanup
import com.rommel.translator.archive.NestedExtractor
import com.rommel.translator.archive.StorageCheck
import com.rommel.translator.archive.TrackedFile
import com.rommel.translator.archive.TransferSpeed
import com.rommel.translator.archive.ZipOutputChanged
import com.rommel.translator.ui.ApkDetails
import com.rommel.translator.ui.ApkDetailsCache
import com.rommel.translator.prefs.ExtractionOptions
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.PasswordCracker
import com.rommel.translator.archive.SafOutput
import com.rommel.translator.archive.SourceAccess
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.archive.extractionProgress
import com.rommel.translator.archive.isDecoderMemoryLimit
import com.rommel.translator.archive.restoredSingleState
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
import com.rommel.translator.prefs.RecentExtract
import com.rommel.translator.prefs.RecentExtractStore
import com.rommel.translator.ui.ApkSession
import com.rommel.translator.watch.DownloadMonitor
import com.rommel.translator.watch.PendingWatchInstall
import com.rommel.translator.watch.installKeepReason
import com.rommel.translator.watch.WatchControl
import com.rommel.translator.watch.WatchDownloadPending
import com.rommel.translator.watch.WatchInstallOffer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 前台服务：普通 ZIP 可直接逐文件写入，其他格式先解码至私有暂存目录。 */
class ExtractService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null
    @Volatile private var cancelled = false
    private var monitor: DownloadMonitor? = null
    private var watchJob: Job? = null
    private var lastWatchReport = 0L
    private val watchTick = object : Runnable {
        override fun run() {
            val active = monitor ?: return
            if (!scope.isActive) return
            if (watchJob?.isActive != true || WatchControl.config(this@ExtractService).value != active.config) {
                syncWatch()
            } else {
                if (SystemClock.elapsedRealtime() - lastWatchReport >= 15_000L) active.refresh()
                mainHandler.postDelayed(this, 15_000L)
            }
            recoverQueue()
        }
    }
    private var watchBatch = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayView: LinearLayout? = null
    private var overlayTitle: TextView? = null
    private var overlayDetail: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayEnabled = false
    private var overlayLevel = 1 // 0 小、1 中、2 大、3 全屏
    private var overlayX = -1
    private var overlayY = -1
    private var overlayDismissedInBackground = false

    @Volatile
    private var paused = false
    @Volatile private var resumeNumber = 0
    private var pausedStage = ""
    private var lastNotified = 0L
    private var lastStage = ""

    /** 定时同步悬浮窗显隐：应用前台隐藏、后台显示；用户点 × 后本次后台不再显示 */
    private val overlaySyncRunnable = object : Runnable {
        override fun run() {
            if (job?.isActive != true) return
            if (AppForegroundState.isForeground) {
                overlayDismissedInBackground = false
                if (overlayView != null) hideOverlayCompat()
            } else if (overlayEnabled && !overlayDismissedInBackground && overlayView == null) {
                showOverlayCompat()
            }
            mainHandler.postDelayed(this, 800)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_WATCH_OFF -> {
                val config = WatchControl.config(this).value
                if (config.enabled) WatchControl.save(this, config.copy(enabled = false), dispatch = false)
                syncWatch()
                return restartMode()
            }
            ACTION_WATCH, null -> {
                syncWatch()
                recoverQueue()
                return restartMode()
            }
            ACTION_CANCEL -> {
                cancelled = true
                job?.cancel() ?: stopIfIdle()
                return restartMode()
            }
            ACTION_PAUSE -> {
                if (job?.isActive != true) {
                    stopIfIdle()
                    return restartMode()
                }
                if (paused) resumeNumber++
                paused = !paused
                val st = ExtractStatus.state.value
                if (paused) {
                    pausedStage = st.stage
                    ExtractStatus.update { it.copy(paused = true, stage = "已暂停", transferText = "") }
                    updateNotification("已暂停", st.percent)
                    updateOverlay("已暂停", st.percent, st.currentFile)
                } else {
                    ExtractStatus.update { it.copy(paused = false, stage = pausedStage, transferText = "") }
                    updateNotification(pausedStage, st.percent)
                    updateOverlay(pausedStage, st.percent, st.currentFile)
                }
                return restartMode()
            }
            ACTION_OVERLAY_ENABLE -> {
                overlayEnabled = true
                overlayDismissedInBackground = false
                if (job?.isActive == true) showOverlayCompat() else stopIfIdle()
                return restartMode()
            }
            ACTION_OVERLAY_DISABLE -> {
                overlayEnabled = false
                hideOverlayCompat()
                stopIfIdle()
                return restartMode()
            }
            ACTION_OVERLAY_SHOW -> {
                overlayEnabled = getSharedPreferences("extract_prefs", MODE_PRIVATE)
                    .getBoolean("overlay_enabled", false)
                if (job?.isActive == true) showOverlayCompat() else stopIfIdle()
                return restartMode()
            }
            ACTION_OVERLAY_HIDE -> {
                hideOverlayCompat()
                stopIfIdle()
                return restartMode()
            }
            ACTION_TEST_NOTIFICATION -> {
                ensureChannel()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_extract)
                    .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher_round))
                    .setContentTitle("译盒通知测试")
                    .setContentText("看到紫色译盒图标就说明通知图标正常")
                    .setAutoCancel(true)
                    .setContentIntent(openAppIntent())
                    .build()
                nm.notify(NOTIF_FINAL_ID, notif)
                stopIfIdle()
                return restartMode()
            }
            ACTION_START -> {
                val id = intent.getStringExtra(EXTRA_BATCH)
                if (job == null && id != null && id == PendingExtractStore.currentId(this) && !ManualCleanup.active.value) {
                    beginQueue(id)
                    if (monitor == null && WatchControl.config(this).value.enabled) syncWatch()
                } else stopIfIdle()
                return restartMode()
            }
        }
        return restartMode()
    }

    private fun restartMode() = when {
        // 监听常驻时按持久队列恢复，避免进程重建后再次执行已经完成的暂停或取消指令。
        monitor != null -> START_STICKY
        job != null -> START_REDELIVER_INTENT
        else -> START_NOT_STICKY
    }

    private fun stopIfIdle() {
        if (job != null || monitor != null) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun recoverQueue() {
        if (monitor == null || job != null || ManualCleanup.active.value) return
        val id = PendingExtractStore.currentId(this) ?: return
        if (ExtractStatus.reserve(recovering = true)) beginQueue(id)
    }

    /** 复用同一个前台服务和单任务队列，监听器无需从后台另启解压服务。 */
    private fun syncWatch() {
        val config = WatchControl.config(this).value
        if (!config.enabled || monitor?.config != config || watchJob?.isActive != true) {
            watchJob?.cancel()
            mainHandler.removeCallbacks(watchTick)
            monitor = null
            if (config.enabled) {
                val next = DownloadMonitor(applicationContext, config)
                monitor = next
                lastWatchReport = SystemClock.elapsedRealtime()
                mainHandler.postDelayed(watchTick, 15_000L)
                watchJob = scope.launch {
                    try {
                        next.run({ reportWatch(next, it) }) { requests ->
                            if (monitor !== next || job != null || !ExtractStatus.reserve()) false
                            else withContext(NonCancellable) {
                                val id = try {
                                    withContext(Dispatchers.IO) { PendingExtractStore.save(this@ExtractService, requests) }
                                } catch (e: Exception) {
                                    ExtractStatus.update { ExtractState(stage = "解压失败", error = e.message ?: "保存监听任务失败") }
                                    return@withContext false
                                }
                                // 保存期间可能收到新的监听指令，不能清除或再次启动已交接的任务。
                                if (job != null) return@withContext false
                                if (monitor !== next || !scope.isActive || PendingExtractStore.currentId(this@ExtractService) != id) {
                                    withContext(Dispatchers.IO) { PendingExtractStore.clear(this@ExtractService, id) }
                                    ExtractStatus.reset()
                                    false
                                } else {
                                    beginQueue(id, freshWatch = true)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        ensureActive()
                        android.util.Log.w("YiboxWatch", "Monitor interrupted: ${e.javaClass.simpleName}")
                        withContext(Dispatchers.Main.immediate) {
                            reportWatch(next, "监听中断，15 秒内自动重试")
                        }
                    }
                }
            } else if (watchBatch) {
                cancelled = true
                job?.cancel()
            }
        } else monitor?.refresh()
        if (job == null) idleOrStop()
    }

    private fun reportWatch(active: DownloadMonitor, status: String) {
        if (monitor !== active) return
        lastWatchReport = SystemClock.elapsedRealtime()
        WatchControl.status.value = status
        if (job != null) return
        val clock = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
        val summary = status.substringBefore(" · ")
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, watchNotification("$clock · $summary"))
        }
    }

    private fun watchNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 3, Intent(this, ExtractService::class.java).setAction(ACTION_WATCH_OFF),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val check = PendingIntent.getForegroundService(
            this, 4, Intent(this, ExtractService::class.java).setAction(ACTION_WATCH),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_extract)
            .setContentTitle("译盒 · 下载后自动解压")
            .setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setContentIntent(openAppIntent())
            .addAction(android.R.drawable.ic_popup_sync, "立即检查", check)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止监听", stop)
            .build()
    }

    private fun idleOrStop() {
        val active = monitor ?: return stopIfIdle()
        ensureChannel()
        val notification = watchNotification("正在检查 ${active.config.folders.size} 个文件夹")
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        active.refresh()
    }

    private fun beginQueue(id: String, freshWatch: Boolean = false): Boolean {
        ExtractStatus.update { ExtractState(running = true, stage = "准备解压") }
        val prefs = getSharedPreferences("extract_prefs", MODE_PRIVATE)
        overlayEnabled = prefs.getBoolean("overlay_enabled", false)
        overlayLevel = prefs.getInt("overlay_level", 1).coerceIn(0, 3)
        overlayDismissedInBackground = false
        paused = false
        try {
            startForegroundCompat("准备解压", 0)
        } catch (e: RuntimeException) {
            // 切换服务类型受限时，保留已落盘的队列并释放占用，稍后由服务重试。
            android.util.Log.w("YiboxWatch", "Cannot promote extraction: ${e.javaClass.simpleName}")
            val message = if (monitor != null) "系统限制后台解压，已保留队列，稍后重试" else "无法启动解压，已保留队列"
            ExtractStatus.update { ExtractState(stage = "等待解压", error = message) }
            monitor?.let { reportWatch(it, message) } ?: stopIfIdle()
            return false
        }
        mainHandler.removeCallbacks(overlaySyncRunnable)
        mainHandler.post(overlaySyncRunnable)
        cancelled = false
        watchBatch = PendingExtractStore.isWatched(this)
        // 先进入 runQueue 的 try/finally，再调度到 IO，立即取消也能清理状态并回到监听。
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { runQueue(id, freshWatch) }
        return true
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(watchTick)
        job?.cancel()
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private data class PublishedItem(
        val state: ExtractState, val complete: Boolean, val apps: List<ExtractedApk>, val appCount: Int
    )

    private suspend fun runQueue(id: String, freshWatch: Boolean) {
        var stats = BatchProgress()
        var total = 0
        var end = ExtractState()
        var unfinishedFolder: String? = null
        fun partialNotice() = unfinishedFolder?.let {
            "请检查「$it」。未完成核对的文件可能会保留，清理中心只列出已登记的内容。"
        }.orEmpty()
        val apps = mutableListOf<ExtractedApk>()
        var appCount = 0
        var offered = 0
        try {
            kotlinx.coroutines.yield()
            var batch = PendingExtractStore.load(this, id) ?: error("未找到解压队列")
            TaskQueue.open(id, batch)
            if (watchBatch) WatchControl.noteQueued(this, batch.requests, batch.progress)
            total = batch.requests.size
            stats = batch.progress
            if (total == 1 && stats.completed == 1) {
                end = stats.restoredSingleState(batch.requests.single().archiveName)
            }
            fun canInstall() = batch.requests.all {
                it.allowAutoInstall && WatchControl.allowInstall(this, it.watchToken)
            }
            // 手动批次沿用整批唯一 APK 的约定。监听任务以每个完整压缩包为单位。
            val autoInstall = !watchBatch && stats.completed == 0 && canInstall()
            while (stats.completed < total) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val index = stats.completed
                val req = batch.requests[index]
                var offer: PendingWatchInstall? = null
                unfinishedFolder = null
                val outcome = try {
                    TaskQueue.checkCancellation()
                    val current = if (batch.retry) WatchControl.refreshManualVolumes(this, req) else req
                    // 恢复游标首项可能已经写出部分文件，暂存写回没有 ZIP 断点可供判断。
                    val item = runExtract(id, current, index + 1, batch,
                        allowWaiting = freshWatch || index > batch.progress.completed) { unfinishedFolder = it }
                    unfinishedFolder = null
                    end = item.state
                    appCount += item.appCount
                    apps.addAll(item.apps.take(MAX_APKS - apps.size))
                    if (watchBatch) offer = PendingWatchInstall.from(
                        req.archiveName, req.watchToken, req.allowAutoInstall, item.complete, item.appCount, item.apps
                    )
                    stats = stats.advance(req.archiveName, null, !item.complete)
                    end.stage
                } catch (e: Exception) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (cancelled) throw CancellationException("取消解压队列")
                    if (TaskQueue.finishFailure() || e is CancellationException) {
                        stats = stats.skip()
                        paused = false
                        end = ExtractState(stage = "已取消", archiveName = req.archiveName, batchSummary = partialNotice())
                        "已取消"
                    } else if (e is WatchDownloadPending) {
                        stats = stats.waitForDownload()
                        end = ExtractState(stage = "等待下载完成", archiveName = req.archiveName,
                            batchSummary = "文件稳定后将自动重新检查")
                        end.stage
                    } else {
                        val msg = friendlyError(e, !req.password.isNullOrEmpty())
                        stats = stats.advance(req.archiveName, msg)
                        end = ExtractState(stage = "解压失败", error = msg, archiveName = req.archiveName, batchSummary = partialNotice())
                        "解压失败 · ${msg.take(180)}"
                    }
                }
                PendingExtractStore.checkpoint(this, id, stats)
                if (offer != null && WatchInstallOffer.add(this, offer)) offered++
                // 先保存游标。若此处进程中断，恢复队列时也会解除相同指纹的处理标记。
                if (stats.waitingAt(index)) WatchControl.noteQueued(this, batch.requests, stats)
                val updated = TaskQueue.advance(id, outcome)
                batch = batch.copy(requests = updated)
                total = updated.size
                if (watchBatch && stats.completed < total) {
                    // 当前包的所有流已关闭，下一包尚未打开。先兑现已成功安装的回执。
                    ApkSession.processConfirmed(this) { root ->
                        val before = apps.size
                        apps.removeAll { it.rootUri == root }
                        appCount -= before - apps.size
                    }
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val summary = if (total > 1) stats.summary(total) else end.batchSummary
            if (total > 1) end = ExtractState(done = stats.succeeded + stats.partial > 0)
            end = end.copy(
                batchTotal = total, batchIndex = total, batchSummary = summary,
                failures = stats.retryItems { index, needsPassword ->
                    FailedExtraction(batch.requests[index].copy(password = null), needsPassword)
                },
                stage = if (total > 1) "批量解压完成" else end.stage,
                percent = if (total > 1) 100 else end.percent,
                apks = apps.toList(), apkCount = appCount,
                autoInstallPending = stats.shouldOfferInstall(autoInstall, appCount) && apps.singleOrNull()?.let { it.modified > 0 } == true &&
                    canInstall(),
                watchToken = batch.requests.firstOrNull()?.watchToken
            )
        } catch (e: CancellationException) {
            end = ExtractState(stage = "已取消", batchTotal = total, apks = apps.toList(), apkCount = appCount,
                batchSummary = listOf(if (total > 1) stats.summary(total) else "", partialNotice())
                    .filter { it.isNotEmpty() }.joinToString("\n"))
            if (!cancelled) throw e // 系统中断，保留当前位置供下次恢复。
        } catch (e: Exception) {
            end = ExtractState(stage = "解压失败", error = friendlyError(e, false))
        } finally {
            TaskQueue.close(id, cancelled)
            releaseWakeLock()
            mainHandler.removeCallbacks(overlaySyncRunnable)
            hideOverlayCompat()
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (cancelled || job?.isActive == true) {
                    withContext(Dispatchers.IO) { PendingExtractStore.clear(this@ExtractService, id) }
                    val result = end
                    val target = result.outputUri?.takeIf { total == 1 }
                    // 单独的安装通知已经覆盖整批时，避免重复发完成通知。其他结果仍保留查看入口。
                    val allOffered = offered > 0 && offered == total && result.error == null && !cancelled
                    if (!allOffered) runCatching {
                        postFinalNotification(
                            if (result.autoInstallPending) "解压完成 · 点此确认安装" else result.stage,
                            if (result.autoInstallPending) result.apks.single().name
                            else if (total == 1 && stats.waitingAt(0)) result.archiveName
                            else result.batchSummary.ifEmpty {
                                result.error ?: if (target == null) result.archiveName else "已解压到：${result.outputFolderName}（点击查看）"
                            },
                            result.outputTreeUri?.toString(), target?.let(DocumentsContract::getDocumentId),
                            result.outputFolderName
                        )
                    }
                }
                job = null
                watchBatch = false
                ExtractStatus.update { end }
                if (ApkSession.hasReceipts(this@ExtractService)) {
                    withContext(Dispatchers.IO) { ApkSession.processConfirmed(this@ExtractService) }
                }
                if (scope.isActive) idleOrStop()
            }
        }
    }

    private data class Staged(val complete: Boolean, val nested: NestedExtractor.Result, val password: String?)

    private suspend fun CoroutineScope.stageArchive(
        req: ExtractRequest, workDir: File, outDir: File, nestedEnabled: Boolean,
        meter: () -> (Long, Long) -> Unit
    ): Staged {
        val prepared = ArchivePreparer.prepare(
            this@ExtractService, req.volumeUris, req.format, req.archiveName, workDir, onBytes = meter()
        ) { p ->
            if (job?.isActive != true) throw CancellationException("cancelled")
            waitIfPaused()
            val mapped = p * 10 / 100
            val cur = if (req.volumeUris.size > 1) "合并分卷（共 ${req.volumeUris.size} 卷）" else req.archiveName
            ExtractStatus.update { it.copy(percent = mapped, stage = "准备压缩包", currentFile = cur) }
            updateNotification("准备压缩包", mapped, cur)
            updateOverlay("准备压缩包", mapped, cur)
        }
        ensureActive()
        waitIfPaused()

        var effectivePassword = req.password?.takeIf { it.isNotEmpty() }
        var usedCrack = false
        if (effectivePassword == null) {
            // 不做字典/穷举破解，只尝试密码本中已经记住的密码
            val savedPasswords = PasswordVault.commonPasswords(this@ExtractService)
            ExtractStatus.update { it.copy(percent = 10, stage = "尝试密码本密码", currentFile = "", transferText = "") }
            updateNotification("尝试密码本密码", 10)
            updateOverlay("尝试密码本密码", 10, req.archiveName)
            val crackResult = PasswordCracker.crack(
                archive = prepared.file,
                format = prepared.format,
                archiveName = req.archiveName,
                volumeFiles = prepared.volumeFiles,
                options = PasswordCracker.Options(
                    preferred = savedPasswords,
                    onlyPreferred = true
                ),
                isCancelled = { job?.isActive != true },
                onProgress = { tried, total, _ ->
                    ensureActive()
                    waitIfPaused()
                    val mapped = 10 + ((tried.toLong() * 20) / total.coerceAtLeast(1)).toInt().coerceIn(0, 20)
                    val cur = "正在尝试密码本中的密码（$tried/$total）"
                    ExtractStatus.update { it.copy(percent = mapped, stage = "尝试密码本密码", currentFile = cur) }
                    updateNotification("尝试密码本密码", mapped, cur)
                    updateOverlay("尝试密码本密码", mapped, cur)
                }
            )
            ensureActive()
            waitIfPaused()
            if (crackResult.encrypted) {
                if (crackResult.password != null) {
                    effectivePassword = crackResult.password
                    usedCrack = true
                    ExtractStatus.update { it.copy(foundPassword = effectivePassword) }
                } else if (savedPasswords.isEmpty()) {
                    throw IllegalStateException("压缩包已加密，请输入密码")
                } else {
                    throw IllegalStateException("压缩包已加密，密码本中没有可用密码，请手动输入密码")
                }
            }
        }

        val cached = prepared.volumeFiles.ifEmpty { listOf(prepared.file) }
        ExtractStatus.update { it.copy(stage = "检查剩余空间", currentFile = req.archiveName, transferText = "") }
        val estimate = if (req.selected == null) StorageCheck.estimateOutput(prepared, req.archiveName, effectivePassword)
            else EntrySelection(req.selected).estimate()
        estimate?.let { info ->
            val shared = StorageCheck.isPrimary(req.outputTreeUri)
            val required = StorageCheck.remainingNeeded(cached.sumOf { it.length() }, info.totalSize,
                shared, info.largestFile)
            StorageCheck.check(required, workDir, "手机存储")
            if (!shared) StorageCheck.checkOutput(this@ExtractService, req.outputTreeUri, info.totalSize)
        }
        ensureActive()
        waitIfPaused()
        val extractBase = if (usedCrack) 30 else 10
        ExtractStatus.update { it.copy(percent = extractBase, stage = "解压中", currentFile = "") }
        updateNotification("解压中", extractBase)
        updateOverlay("解压中", extractBase, req.archiveName)
        val outerComplete = ArchiveExtractor.extract(prepared.file, prepared.format, req.archiveName, effectivePassword, outDir, prepared.volumeFiles, onBytes = meter(), selected = req.selected) { p, file ->
            ensureActive()
            waitIfPaused()
            val mapped = extractionProgress(extractBase, p)
            ExtractStatus.update { it.copy(percent = mapped, stage = "解压中", currentFile = file) }
            updateNotification("解压中", mapped, file)
            updateOverlay("解压中", mapped, file)
        }
        ensureActive()
        waitIfPaused()
        if (outDir.walkTopDown().drop(1).none { it.isFile || it.isDirectory }) {
            throw IllegalStateException("压缩包内没有可解压的内容，可能已损坏、不完整或格式特殊")
        }
        // 解码器已关闭，先释放本次准备阶段的私有副本，为写入目标目录腾出空间。
        cached.filter { it.parentFile == workDir }.forEach { it.delete() }
        val nested = if (outerComplete && nestedEnabled &&
            ExtractionOptions.enabled(this@ExtractService, ExtractionOptions.NESTED)) {
            updateNotification("检查内层压缩包", 80)
            NestedExtractor.extract(outDir) { name ->
                ensureActive()
                waitIfPaused()
                ExtractStatus.update { it.copy(stage = "解压内层压缩包", currentFile = name, transferText = "") }
            }
        } else NestedExtractor.Result(0, 0)
        val complete = outerComplete && nested.skipped == 0
        if (req.watchToken != null) {
            val latest = req.volumeUris.mapNotNull { CleanupDocuments.snapshot(this@ExtractService, it) }
            WatchControl.verify(this@ExtractService, req, latest, checkGroup = false)
        }
        ensureActive()
        waitIfPaused()

        ExtractStatus.update { it.copy(percent = 80, stage = "写入输出目录", currentFile = "", transferText = "") }
        updateOverlay("写入输出目录", 80)
        return Staged(complete, nested, effectivePassword)
    }

    private suspend fun runExtract(
        id: String, req: ExtractRequest, index: Int, batch: PendingExtractStore.Batch, allowWaiting: Boolean,
        onStagedOutput: (String) -> Unit
    ): PublishedItem = withContext(Dispatchers.IO) {
        val total = batch.requests.size
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Translator:extract").apply {
            setReferenceCounted(false)
            acquire(120 * 60 * 1000L)
        }
        val workDir = File(cacheDir, "extract_work").apply { deleteRecursively(); mkdirs() }
        val outDir = File(cacheDir, "extract_out").apply { deleteRecursively(); mkdirs() }
        try {
            waitIfPaused()
            ExtractStatus.update {
                it.copy(
                    running = true, paused = paused, done = false, error = null, percent = 0,
                    batchIndex = index, batchTotal = total,
                    stage = "准备压缩包", currentFile = "", transferText = "",
                    outputFolderName = req.outputFolderName, outputTreeUri = req.outputTreeUri,
                    outputUri = null, foundPassword = null,
                    archiveName = req.archiveName, sourceDeletePlan = null
                )
            }
            updateNotification("准备压缩包", 0)
            updateOverlay("准备压缩包", 0, req.archiveName)

            val whole = req.selected == null
            fun canClean() = whole && !req.watchKeepFiles && req.manualFingerprint != "" &&
                WatchControl.allowCleanup(this@ExtractService, req.watchToken)
            val cleanupEnabled = canClean() && batch.cleanupAfterInstall && InstallCleanup.enabled(this@ExtractService)
            val deleteRequested = canClean() && batch.deleteSources && SourceCleanup.enabled(this@ExtractService)
            val nestedEnabled = whole && ExtractionOptions.enabled(this@ExtractService, ExtractionOptions.NESTED)
            val access = SourceAccess.capture(this@ExtractService, req.volumeUris)
            val sources = req.volumeUris.mapNotNull { CleanupDocuments.snapshot(this@ExtractService, it) }
            val checkpointFile = PendingExtractStore.zipCheckpoint(this@ExtractService, id, index)
            try {
                WatchControl.verify(this@ExtractService, req, sources, allowWaiting =
                    allowWaiting && req.watchToken != null && !batch.retry && !checkpointFile.exists())
            } catch (e: WatchDownloadPending) {
                waitIfPaused()
                throw e
            }
            if (req.watchToken == null && sources.size == req.volumeUris.size) runCatching {
                WatchControl.noteManual(this@ExtractService, sources)
            }
            fun meter(): (Long, Long) -> Unit {
                val speed = TransferSpeed()
                var generation = resumeNumber
                return { done, total ->
                    ensureActive()
                    waitIfPaused()
                    if (generation != resumeNumber) {
                        speed.reset()
                        generation = resumeNumber
                    }
                    val reading = speed.sample(done, total, SystemClock.elapsedRealtime())
                    if (reading != null) {
                        val label = reading.label()
                        ExtractStatus.update { if (it.paused) it else it.copy(transferText = label) }
                        val state = ExtractStatus.state.value
                        updateNotification(state.stage, state.percent, state.currentFile)
                    }
                }
            }
            val apps = mutableListOf<TrackedFile>()
            val previews = mutableMapOf<TrackedFile, ApkDetails>()
            var verifyGeneration: Int? = null
            var appCount = 0
            fun addApk(entry: TrackedFile, expectedSize: Long, file: File? = null) {
                if (!entry.name.endsWith(".apk", true)) return
                appCount++
                if (entry.size == expectedSize && entry.size > 0 && apps.size < MAX_APKS) {
                    apps += entry
                    if (file != null && previews.size < 24) {
                        ApkDetailsCache.preview(this@ExtractService, file, entry)?.let { previews[entry] = it }
                    }
                }
            }
            val complete: Boolean
            val effectivePassword: String?
            val deleteAfterExtract: Boolean
            var stage: String
            var outputVerified = true
            var keepReason = ""
            val outputParent = req.outputParentDocId?.takeIf { it.isNotBlank() }
                ?: DocumentsContract.getTreeDocumentId(req.outputTreeUri)
            val recorder = InstallCleanup.Recorder(this@ExtractService, workDir, outputParent, access.generation) {
                !isActive && !cancelled && checkpointFile.exists()
            }
            val published = recorder.use { log ->
                val direct = LocalZip.publishIfSupported(
                    this@ExtractService, req, sources.singleOrNull(), nestedEnabled,
                    checkpointFile, log,
                    onFile = { addApk(it, it.size) },
                    checkActive = { ensureActive(); waitIfPaused() },
                    onProgress = { label, name, percent ->
                        if (percent >= 80 && verifyGeneration == null) verifyGeneration = resumeNumber
                        ExtractStatus.update { it.copy(percent = percent, stage = label, currentFile = name,
                            transferText = if (it.stage == label) it.transferText else "") }
                        updateNotification(label, percent, name)
                        updateOverlay(label, percent, name)
                    },
                    onBytes = meter()
                )
                val staged = if (direct == null) stageArchive(req, workDir, outDir, nestedEnabled, ::meter) else null
                complete = staged?.complete ?: true
                effectivePassword = staged?.password
                val nested = staged?.nested ?: NestedExtractor.Result(0, 0)
                deleteAfterExtract = complete && deleteRequested && SourceCleanup.enabled(this@ExtractService)
                stage = when {
                    !complete -> "未能确认全部内容完整，已保留原包并跳过自动清理"
                    !whole -> "已提取所选 ${req.selected!!.size} 项，已保留原包"
                    direct != null && direct.resumed > 0 -> "续解完成，已跳过 ${direct.resumed} 个核对通过的文件"
                    direct?.continued == true -> "续解完成"
                    else -> "解压完成"
                }
                if (nested.extracted > 0) stage += "，已展开 ${nested.extracted} 个内包"
                if (nested.skipped > 0) stage += "，跳过 ${nested.skipped} 个内包"
                val readMeter = meter()
                var lastWritePercent = -1
                var lastLabel = ""
                val output = direct?.output ?: SafOutput.publishToTree(
                    this@ExtractService, outDir, workDir, req.outputTreeUri, req.outputFolderName,
                    req.outputParentDocId,
                    protectedIds = req.volumeUris.mapNotNullTo(hashSetOf()) { uri ->
                        if (uri.authority != req.outputTreeUri.authority) null
                        else runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                    },
                    onFileWritten = { entry, file ->
                        if (complete) addApk(entry, entry.size, file)
                    },
                    onVerified = log::add, onDirectoryCreated = { title, uri ->
                        onStagedOutput(title)
                        log.directory(title, uri)
                    },
                    checkActive = { ensureActive(); waitIfPaused() },
                    onWriteBytes = meter(),
                    onReadBytes = { done, total ->
                        if (verifyGeneration == null) verifyGeneration = resumeNumber
                        readMeter(done, total)
                    }
                ) { label, percent ->
                    if (percent == lastWritePercent && label == lastLabel) return@publishToTree
                    lastWritePercent = percent
                    lastLabel = label
                    ExtractStatus.update { it.copy(percent = percent, stage = label, currentFile = "",
                        transferText = if (it.stage == label) it.transferText else "") }
                    updateNotification(label, percent)
                    updateOverlay(label, percent)
                }
                ensureActive()
                if (req.watchToken != null) {
                    val latest = req.volumeUris.mapNotNull { CleanupDocuments.snapshot(this@ExtractService, it) }
                    WatchControl.verify(this@ExtractService, req, latest)
                }
                waitIfPaused()
                ensureActive()
                TaskQueue.finishWriting()
                // 暂停期间，用户可能更改前面已核对的文件。继续显示输出，但不再允许自动处理。
                val interrupted = paused || verifyGeneration?.let { it != resumeNumber } == true
                outputVerified = output.verified && !interrupted
                if (!outputVerified) {
                    log.add(null)
                    apps.clear()
                    appCount = 0
                    val reason = if (interrupted) "核对期间曾暂停" else "输出信息有变化或未能完整核对"
                    stage = "$reason，已保留原包并跳过安装和自动清理"
                } else {
                    ApkDetailsCache.publish(previews)
                }
                val trackForInstall = complete && cleanupEnabled && InstallCleanup.enabled(this@ExtractService) && appCount > 0
                val deferred = SourceCleanup.sourcesForInstall(sources, deleteAfterExtract || !whole)
                val registered = complete && outputVerified && log.register(
                    output, deferred, if (deleteAfterExtract || !whole) 0 else req.volumeUris.size,
                    trackForInstall, watchToken = req.watchToken
                )
                if (complete && outputVerified && !registered) {
                    stage += if (trackForInstall) "，无法登记安装后清理" else "，未登记清理清单"
                }
                if (appCount > 0) keepReason = if (req.watchKeepFiles) "此包在开启监听或授权清理前已存在，安装后保留文件"
                else installKeepReason(
                    whole && complete, WatchControl.allowCleanup(this@ExtractService, req.watchToken),
                    req.manualFingerprint != "", trackForInstall, registered
                )
                output
            }
            // 到这里所有目标流都已关闭。清理失败单独报告，不重跑已经成功的解压任务。
            val cleanup = SourceCleanup.remove(
                sources, req.volumeUris.size, deleteAfterExtract && canClean() && SourceCleanup.enabled(this@ExtractService),
                outputVerified, access = access,
                snapshot = { CleanupDocuments.snapshot(this@ExtractService, Uri.parse(it)) },
                canDelete = { CleanupDocuments.supportsDelete(this@ExtractService, Uri.parse(it)) },
                delete = {
                    isActive && canClean() && SourceCleanup.enabled(this@ExtractService) &&
                        CleanupDocuments.delete(this@ExtractService, Uri.parse(it))
                }
            )
            if (outputVerified && cleanup.notice.isNotBlank()) stage += "，${cleanup.notice}"
            val outUri = published.uri
            val result = ExtractStatus.state.value.copy(
                running = false, paused = false, done = true, percent = 100,
                stage = stage, currentFile = "", transferText = "", outputUri = outUri, outputFolderName = published.title,
                sourceDeletePlan = SourceCleanup.quickDeletePlan(
                    sources, req.volumeUris.size, whole && complete, outputVerified, cleanup.deleted, access
                )
            )
            // 记住解压成功的密码
            if (effectivePassword != null && complete && outputVerified) {
                PasswordVault.save(this@ExtractService, req.archiveName, effectivePassword)
            }
            // 记录最近解压结果，供首页列表和桌面快捷方式使用
            val outDocId = runCatching { DocumentsContract.getDocumentId(outUri) }.getOrNull()
            if (outDocId != null) {
                RecentExtractStore.add(
                    this@ExtractService,
                    RecentExtract(
                        archiveName = req.archiveName,
                        outputTitle = published.title,
                        outputTreeUri = req.outputTreeUri.toString(),
                        outputDocId = outDocId,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
            val shortcuts = apps.map {
                ExtractedApk(it.uri, it.name, it.size, it.modified, published.title, outUri.toString(), keepReason)
            }
            PublishedItem(result, complete && outputVerified, shortcuts, appCount)
        } finally {
            releaseWakeLock()
            workDir.deleteRecursively()
            outDir.deleteRecursively()
        }
    }

    private fun friendlyError(e: Throwable, hadPassword: Boolean): String {
        val raw = (e.message ?: "").trim()
        val lower = raw.lowercase()
        return when {
            e is ZipOutputChanged -> raw
            e.isDecoderMemoryLimit() -> "压缩包的解码内存需求超过应用上限，请用更小的字典重新打包或在电脑上解压"
            raw.contains("密码本中没有可用密码") -> "压缩包已加密，密码本中没有可用密码，请手动输入密码"
            raw.contains("未找到常见简单密码") -> "未找到常见简单密码，请手动输入密码"
            lower.contains("bad 7z signature") ->
                "不是有效的 7z 文件（可能文件损坏、缺少分卷或实际是其他格式）"
            lower.contains("password") || lower.contains("密码") || lower.contains("encrypted") ->
                if (hadPassword) "密码错误，请重试" else "压缩包已加密，请输入密码"
            lower.contains("checksum") || lower.contains("crc") || lower.contains("wrong") ->
                "密码错误或压缩包已损坏（校验失败）"
            lower.contains("central directory") || lower.contains("unexpected end") || lower.contains("end of central") ->
                "压缩包已损坏或不完整（无法读取中央目录）"
            lower.contains("no space") || lower.contains("enospc") || lower.contains("disk full") ->
                "存储空间不足，请清理空间后重试"
            lower.contains("unsupported") || lower.contains("not supported") ->
                "暂不支持该压缩包类型或版本：$raw"
            raw.isNotEmpty() -> "解压失败：$raw"
            else -> "解压失败：${e.javaClass.simpleName}"
        }
    }

    private fun waitIfPaused() {
        TaskQueue.checkCancellation()
        while (paused) {
            TaskQueue.checkCancellation()
            if (job?.isActive != true) throw CancellationException("cancelled")
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                throw CancellationException("cancelled")
            }
        }
    }

    private fun showOverlayCompat() {
        if (!overlayEnabled) return
        if (!Settings.canDrawOverlays(this)) return
        mainHandler.post {
            if (overlayView != null) return@post
            val density = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            fun makeButton(label: String, color: Int, onClick: () -> Unit): TextView {
                return TextView(this).apply {
                    text = label
                    textSize = 13f
                    setTextColor(color)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    isClickable = true
                    setOnClickListener { onClick() }
                }
            }

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#E61B1B24"))
                    setStroke(dp(1), Color.parseColor("#665B5BFF"))
                }
                setPadding(dp(14), dp(10), dp(14), dp(8))
                elevation = dp(6).toFloat()
            }
            val title = TextView(this).apply {
                text = "解压中 0%"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            }
            val detail = TextView(this).apply {
                text = "准备中…"
                setTextColor(Color.parseColor("#CCFFFFFF"))
                textSize = 11f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            buttons.addView(makeButton("−", Color.WHITE) { changeOverlayLevel(-1) })
            buttons.addView(makeButton("＋", Color.WHITE) { changeOverlayLevel(1) })
            // “×”只是临时收起；回到应用后再退到后台会重新显示
            buttons.addView(makeButton("×", Color.parseColor("#FF8A8A")) {
                overlayDismissedInBackground = true
                hideOverlayCompat()
            })
            container.addView(title)
            container.addView(detail)
            container.addView(buttons)

            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val type = if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(180)
            }
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            container.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x
                        startY = lp.y
                        touchX = event.rawX
                        touchY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (overlayLevel < 3) {
                            lp.x = startX + (event.rawX - touchX).toInt()
                            lp.y = startY + (event.rawY - touchY).toInt()
                            overlayX = lp.x
                            overlayY = lp.y
                            wm.updateViewLayout(container, lp)
                        }
                        true
                    }
                    else -> false
                }
            }
            try {
                wm.addView(container, lp)
                overlayView = container
                overlayTitle = title
                overlayDetail = detail
                overlayParams = lp
                val st = ExtractStatus.state.value
                title.text = "${st.stage.ifBlank { "解压中" }} ${st.percent}%"
                detail.text = if (st.currentFile.isBlank()) st.stage
                else "${st.stage} · ${st.currentFile}"
                applyOverlayStyle()
            } catch (_: Exception) {
            }
        }
    }

    private fun changeOverlayLevel(delta: Int) {
        if (delta < 0 && overlayLevel == 0) {
            // 已经最小，再缩小就临时隐藏悬浮窗（回应用后再退到后台会重新显示）
            overlayDismissedInBackground = true
            hideOverlayCompat()
            return
        }
        if (delta > 0 && overlayLevel >= 3) return
        overlayLevel = (overlayLevel + delta).coerceIn(0, 3)
        getSharedPreferences("extract_prefs", MODE_PRIVATE)
            .edit().putInt("overlay_level", overlayLevel).apply()
        applyOverlayStyle()
    }

    private fun applyOverlayStyle() {
        val container = overlayView ?: return
        val lp = overlayParams ?: return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        if (overlayLevel == 3) {
            if (lp.width != WindowManager.LayoutParams.MATCH_PARENT) {
                overlayX = lp.x
                overlayY = lp.y
            }
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.x = 0
            lp.y = 0
            container.gravity = Gravity.CENTER
            container.background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9000000"))
            }
            container.setPadding(dp(24), dp(24), dp(24), dp(24))
            overlayTitle?.textSize = 26f
            overlayDetail?.textSize = 16f
            overlayTitle?.gravity = Gravity.CENTER
            overlayDetail?.gravity = Gravity.CENTER
        } else {
            val titleSize = when (overlayLevel) {
                0 -> 12f
                2 -> 18f
                else -> 14f
            }
            val detailSize = when (overlayLevel) {
                0 -> 10f
                2 -> 13f
                else -> 11f
            }
            val pad = when (overlayLevel) {
                0 -> 10
                2 -> 14
                else -> 12
            }
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            if (overlayX >= 0 && overlayY >= 0) {
                lp.x = overlayX
                lp.y = overlayY
            }
            container.gravity = Gravity.START
            container.background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E61B1B24"))
                setStroke(dp(1), Color.parseColor("#665B5BFF"))
            }
            container.setPadding(dp(pad), dp(10), dp(pad), dp(8))
            overlayTitle?.textSize = titleSize
            overlayDetail?.textSize = detailSize
            overlayTitle?.gravity = Gravity.START
            overlayDetail?.gravity = Gravity.START
        }
        try {
            wm.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
    }

    private fun updateOverlay(stage: String, percent: Int, detail: String = "") {
        if (overlayView == null) return
        mainHandler.post {
            overlayTitle?.text = "$stage ${percent.coerceIn(0, 100)}%"
            overlayDetail?.text = if (detail.isBlank()) stage else "$stage · $detail"
        }
    }

    private fun hideOverlayCompat() {
        mainHandler.post {
            overlayView?.let { view ->
                try {
                    (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
                } catch (_: Exception) {
                }
            }
            overlayView = null
            overlayTitle = null
            overlayDetail = null
            overlayParams = null
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(CHANNEL_ID, "解压进度", NotificationManager.IMPORTANCE_LOW)
            channel.description = "显示后台解压任务的进度"
            nm.createNotificationChannel(channel)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildOngoingNotification(stage: String, percent: Int, detail: String? = null): Notification {
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ExtractService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val p = percent.coerceIn(0, 100)
        val current = ExtractStatus.state.value
        val label = if (current.batchTotal > 1) "批量解压 ${current.batchIndex}/${current.batchTotal}" else "压缩包解压"
        val text = listOfNotNull(stage, current.transferText.takeIf { it.isNotEmpty() },
            detail?.takeIf { it.isNotBlank() }).joinToString(" · ")
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_extract)
            .setContentTitle(if (paused) "已暂停 $p%" else "$label · $p%")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .setProgress(100, p, false)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelIntent)
            .build()
    }

    private fun startForegroundCompat(stage: String, percent: Int) {
        ensureChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildOngoingNotification(stage, percent),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun updateNotification(stage: String, percent: Int, detail: String? = null) {
        val now = SystemClock.elapsedRealtime()
        if (lastStage == stage && now - lastNotified < 800) return
        lastStage = stage
        lastNotified = now
        ensureChannel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildOngoingNotification(stage, percent, detail))
    }

    private fun postFinalNotification(
        title: String,
        text: String,
        openResultTree: String? = null,
        openResultDoc: String? = null,
        openResultTitle: String? = null
    ) {
        ensureChannel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val contentIntent = if (openResultTree != null && openResultDoc != null) {
            val resultIntent = Intent(this, MainActivity::class.java).apply {
                action = IntentExtras.ACTION_OPEN_RESULT
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(IntentExtras.EXTRA_RESULT_TREE, openResultTree)
                putExtra(IntentExtras.EXTRA_RESULT_DOC, openResultDoc)
                putExtra(IntentExtras.EXTRA_RESULT_TITLE, openResultTitle ?: "解压结果")
            }
            PendingIntent.getActivity(
                this, 2, resultIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            openAppIntent()
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_extract)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher_round))
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        nm.notify(NOTIF_FINAL_ID, notif)
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "extract_progress"
        private const val NOTIF_ID = 1001
        private const val NOTIF_FINAL_ID = 1002
        private const val ACTION_WATCH = "com.rommel.translator.action.WATCH_DOWNLOADS"
        private const val ACTION_WATCH_OFF = "com.rommel.translator.action.STOP_WATCH"
        private const val ACTION_START = "com.rommel.translator.action.START_EXTRACT"
        private const val ACTION_CANCEL = "com.rommel.translator.action.CANCEL_EXTRACT"
        private const val ACTION_PAUSE = "com.rommel.translator.action.PAUSE_EXTRACT"
        private const val ACTION_OVERLAY_ENABLE = "com.rommel.translator.action.OVERLAY_ENABLE"
        private const val ACTION_OVERLAY_DISABLE = "com.rommel.translator.action.OVERLAY_DISABLE"
        private const val ACTION_OVERLAY_SHOW = "com.rommel.translator.action.OVERLAY_SHOW"
        private const val ACTION_OVERLAY_HIDE = "com.rommel.translator.action.OVERLAY_HIDE"
        private const val ACTION_TEST_NOTIFICATION = "com.rommel.translator.action.TEST_NOTIFICATION"
        private const val EXTRA_BATCH = "batch"
        private const val MAX_APKS = 50
        private val submissions = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun configureWatch(context: Context, enabled: Boolean) {
            val intent = Intent(context, ExtractService::class.java).setAction(ACTION_WATCH)
            try {
                if (enabled) ContextCompat.startForegroundService(context, intent)
                else context.startService(intent)
            } catch (_: Exception) {
                WatchControl.status.value = "监听未启动，请重新打开译盒"
            }
        }

        fun start(context: Context, request: ExtractRequest) = startBatch(context, listOf(request))

        fun startBatch(context: Context, requests: List<ExtractRequest>, retry: Boolean = false) {
            if (requests.isEmpty() || ExtractStatus.state.value.running) return
            if (ManualCleanup.active.value) {
                Toast.makeText(context, "请等待当前清理完成", Toast.LENGTH_SHORT).show()
                return
            }
            val app = context.applicationContext
            if (!ExtractStatus.reserve()) return
            submissions.launch {
                val id = try {
                    PendingExtractStore.save(app, requests, retry)
                } catch (e: Exception) {
                    ExtractStatus.update { ExtractState(stage = "解压失败", error = e.message ?: "无法保存解压队列") }
                    return@launch
                }
                launchQueue(app, id)
            }
        }

        fun resumePending(context: Context): Boolean {
            if (ExtractStatus.state.value.running || ManualCleanup.active.value) return false
            val id = PendingExtractStore.currentId(context) ?: return false
            if (!ExtractStatus.reserve(recovering = true)) return false
            return launchQueue(context, id, recovering = true)
        }

        private fun launchQueue(context: Context, id: String, recovering: Boolean = false): Boolean {
            ExtractStatus.update { ExtractState(running = true, stage = "准备解压") }
            return try {
                val intent = Intent(context, ExtractService::class.java)
                    .setAction(ACTION_START).putExtra(EXTRA_BATCH, id)
                checkNotNull(ContextCompat.startForegroundService(context, intent))
                true
            } catch (e: Exception) {
                if (!recovering) PendingExtractStore.clear(context, id)
                val message = if (recovering) "续解服务未启动，已保留任务，请重新打开译盒重试"
                    else "无法启动解压服务，请重新打开应用后重试"
                ExtractStatus.update { ExtractState(stage = "解压失败", error = message) }
                false
            }
        }

        fun cancel(context: Context) {
            if (!ExtractStatus.state.value.canControl) return
            context.startService(
                Intent(context, ExtractService::class.java).setAction(ACTION_CANCEL)
            )
        }

        /** 发送一条测试通知，用于检查通知栏图标是否正常 */
        fun testNotification(context: Context) {
            context.startService(
                Intent(context, ExtractService::class.java).setAction(ACTION_TEST_NOTIFICATION)
            )
        }

        /** 暂停 / 继续解压 */
        fun togglePause(context: Context) {
            if (ExtractStatus.state.value.canControl) {
                context.startService(
                    Intent(context, ExtractService::class.java).setAction(ACTION_PAUSE)
                )
            }
        }

        /** 开启悬浮窗进度并立即作用于当前任务 */
        fun enableOverlay(context: Context) {
            context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("overlay_enabled", true).apply()
            if (ExtractStatus.state.value.running) {
                context.startService(
                    Intent(context, ExtractService::class.java).setAction(ACTION_OVERLAY_ENABLE)
                )
            }
        }

        /** 关闭悬浮窗进度并立即生效 */
        fun disableOverlay(context: Context) {
            context.getSharedPreferences("extract_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("overlay_enabled", false).apply()
            if (ExtractStatus.state.value.running) {
                context.startService(
                    Intent(context, ExtractService::class.java).setAction(ACTION_OVERLAY_DISABLE)
                )
            }
        }

        /** 应用退到后台时调用：按开关重新显示悬浮窗 */
        fun showOverlay(context: Context) {
            if (ExtractStatus.state.value.running) {
                context.startService(
                    Intent(context, ExtractService::class.java).setAction(ACTION_OVERLAY_SHOW)
                )
            }
        }

        /** 应用回到前台时调用：隐藏悬浮窗，避免遮挡自己的界面 */
        fun hideOverlay(context: Context) {
            if (ExtractStatus.state.value.running) {
                context.startService(
                    Intent(context, ExtractService::class.java).setAction(ACTION_OVERLAY_HIDE)
                )
            }
        }

    }
}
