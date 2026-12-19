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
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.archive.InstallCleanup
import com.rommel.translator.archive.PasswordCracker
import com.rommel.translator.archive.SafOutput
import com.rommel.translator.archive.SourceCleanup
import com.rommel.translator.archive.extractionProgress
import com.rommel.translator.archive.isDecoderMemoryLimit
import com.rommel.translator.prefs.PasswordVault
import com.rommel.translator.prefs.PendingExtractStore
import com.rommel.translator.prefs.RecentExtract
import com.rommel.translator.prefs.RecentExtractStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 前台服务：在后台完成“合并分卷 → 解压到临时目录 → 写入 SAF 输出目录” */
class ExtractService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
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
            ACTION_CANCEL -> {
                job?.cancel()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (job?.isActive != true) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                paused = !paused
                val st = ExtractStatus.state.value
                if (paused) {
                    ExtractStatus.update { it.copy(paused = true, stage = "已暂停") }
                    updateNotification("已暂停", st.percent)
                    updateOverlay("已暂停", st.percent, st.currentFile)
                } else {
                    ExtractStatus.update { it.copy(paused = false, stage = "解压中") }
                    updateNotification("解压中", st.percent)
                    updateOverlay("解压中", st.percent, st.currentFile)
                }
                return START_NOT_STICKY
            }
            ACTION_OVERLAY_ENABLE -> {
                overlayEnabled = true
                overlayDismissedInBackground = false
                if (job?.isActive == true) showOverlayCompat() else stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OVERLAY_DISABLE -> {
                overlayEnabled = false
                hideOverlayCompat()
                if (job?.isActive != true) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OVERLAY_SHOW -> {
                overlayEnabled = getSharedPreferences("extract_prefs", MODE_PRIVATE)
                    .getBoolean("overlay_enabled", false)
                if (job?.isActive == true) showOverlayCompat() else stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OVERLAY_HIDE -> {
                hideOverlayCompat()
                if (job?.isActive != true) stopSelf()
                return START_NOT_STICKY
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
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val request = parseRequest(intent)
                if (request == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val overlayPrefs = getSharedPreferences("extract_prefs", MODE_PRIVATE)
                overlayEnabled = overlayPrefs.getBoolean("overlay_enabled", false)
                overlayLevel = overlayPrefs.getInt("overlay_level", 1).coerceIn(0, 3)
                overlayDismissedInBackground = false
                paused = false
                startForegroundCompat("准备解压", 0)
                mainHandler.removeCallbacks(overlaySyncRunnable)
                mainHandler.post(overlaySyncRunnable)
                // 持久化任务：应用被系统杀掉后，重新打开可自动继续
                PendingExtractStore.save(this, request)
                if (job?.isActive == true) job?.cancel()
                job = scope.launch { runExtract(request) }
                return START_REDELIVER_INTENT
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private suspend fun runExtract(req: ExtractRequest) = withContext(Dispatchers.IO) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Translator:extract").apply {
            setReferenceCounted(false)
            acquire(120 * 60 * 1000L)
        }
        val workDir = File(cacheDir, "extract_work").apply { deleteRecursively(); mkdirs() }
        val outDir = File(cacheDir, "extract_out").apply { deleteRecursively(); mkdirs() }
        try {
            ExtractStatus.update {
                it.copy(
                    running = true, paused = false, done = false, error = null, percent = 0,
                    stage = "准备压缩包", currentFile = "",
                    outputFolderName = req.outputFolderName, outputTreeUri = req.outputTreeUri,
                    outputUri = null, foundPassword = null,
                    archiveName = req.archiveName, sourceUris = req.volumeUris
                )
            }
            updateNotification("准备压缩包", 0)
            updateOverlay("准备压缩包", 0, req.archiveName)

            val cleanupEnabled = InstallCleanup.enabled(this@ExtractService)
            val deleteRequested = SourceCleanup.enabled(this@ExtractService)
            val sources = if (cleanupEnabled || deleteRequested) req.volumeUris.mapNotNull {
                CleanupDocuments.snapshot(this@ExtractService, it)
            } else emptyList()
            val prepared = ArchivePreparer.prepare(
                this@ExtractService, req.volumeUris, req.format, req.archiveName, workDir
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
                ExtractStatus.update { it.copy(percent = 10, stage = "尝试密码本密码", currentFile = "") }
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

            val extractBase = if (usedCrack) 30 else 10
            ExtractStatus.update { it.copy(percent = extractBase, stage = "解压中", currentFile = "") }
            updateNotification("解压中", extractBase)
            updateOverlay("解压中", extractBase, req.archiveName)
            val complete = ArchiveExtractor.extract(prepared.file, prepared.format, req.archiveName, effectivePassword, outDir, prepared.volumeFiles) { p, file ->
                ensureActive()
                waitIfPaused()
                val mapped = extractionProgress(extractBase, p)
                ExtractStatus.update { it.copy(percent = mapped, stage = "解压中", currentFile = file) }
                updateNotification("解压中", mapped, file)
                updateOverlay("解压中", mapped, file)
            }
            ensureActive()
            waitIfPaused()
            if (outDir.walkTopDown().none { it.isFile }) {
                throw IllegalStateException("压缩包内没有可解压的文件，可能已损坏、不完整或格式特殊")
            }
            // 解码器已关闭，先释放本次准备阶段的私有副本，为写入目标目录腾出空间。
            prepared.volumeFiles.ifEmpty { listOf(prepared.file) }
                .filter { it.parentFile == workDir }.forEach { it.delete() }

            ExtractStatus.update { it.copy(percent = 80, stage = "写入输出目录", currentFile = "") }
            updateOverlay("写入输出目录", 80)
            val trackForInstall = complete && cleanupEnabled && InstallCleanup.enabled(this@ExtractService) &&
                outDir.walkTopDown().any { it.isFile && it.extension.equals("apk", ignoreCase = true) }
            val deleteAfterExtract = complete && deleteRequested && SourceCleanup.enabled(this@ExtractService)
            val recorder = if (trackForInstall) InstallCleanup.Recorder(this@ExtractService, workDir) else null
            var stage = if (complete) "解压完成" else "未能确认全部内容完整，已保留原包并跳过自动清理"
            var lastWritePercent = -1
            var outputVerified = true
            val published = recorder.use { log ->
                val checkWritten: ((Uri, Long) -> Unit)? = if (deleteAfterExtract || log != null) {
                    { uri, expectedSize ->
                        val entry = CleanupDocuments.snapshot(this@ExtractService, uri)
                        if (entry?.size != expectedSize) outputVerified = false
                        log?.add(entry?.takeIf { it.size == expectedSize })
                    }
                } else null
                val output = SafOutput.publishToTree(
                    this@ExtractService, outDir, req.outputTreeUri, req.outputFolderName,
                    req.outputParentDocId, checkWritten
                ) { p ->
                    ensureActive()
                    waitIfPaused()
                    val mapped = 80 + (p * 19 / 100)
                    if (mapped == lastWritePercent) return@publishToTree
                    lastWritePercent = mapped
                    ExtractStatus.update { it.copy(percent = mapped, stage = "写入输出目录", currentFile = "") }
                    updateNotification("写入输出目录", mapped)
                    updateOverlay("写入输出目录", mapped)
                }
                ensureActive()
                val deferred = SourceCleanup.sourcesForInstall(sources, deleteAfterExtract)
                if (log != null && !log.register(output, deferred, if (deleteAfterExtract) 0 else req.volumeUris.size)) {
                    stage += "，无法登记安装后清理"
                }
                output
            }
            waitIfPaused()
            ensureActive()
            // 到这里所有目标流都已关闭。清理失败单独报告，不重跑已经成功的解压任务。
            PendingExtractStore.clear(this@ExtractService)
            val cleanup = SourceCleanup.remove(
                sources, req.volumeUris.size, deleteAfterExtract && SourceCleanup.enabled(this@ExtractService),
                outputVerified,
                snapshot = { CleanupDocuments.snapshot(this@ExtractService, Uri.parse(it)) },
                canDelete = { CleanupDocuments.supportsDelete(this@ExtractService, Uri.parse(it)) },
                delete = {
                    ensureActive()
                    SourceCleanup.enabled(this@ExtractService) && CleanupDocuments.delete(this@ExtractService, Uri.parse(it))
                }
            )
            if (cleanup.notice.isNotBlank()) stage += "，${cleanup.notice}"
            val outUri = published.uri
            ExtractStatus.update {
                it.copy(
                    running = false, paused = false, done = true, percent = 100,
                    stage = stage, currentFile = "", outputUri = outUri, outputFolderName = published.title,
                    sourceUris = req.volumeUris.drop(cleanup.deleted)
                )
            }
            // 记住解压成功的密码
            if (effectivePassword != null) {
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
            updateOverlay(stage, 100, published.title)
            postFinalNotification(
                stage, "已解压到：${published.title}（点击查看）",
                openResultTree = req.outputTreeUri.toString(),
                openResultDoc = outDocId,
                openResultTitle = published.title
            )
        } catch (e: CancellationException) {
            ExtractStatus.update {
                it.copy(running = false, paused = false, done = false, error = null, stage = "已取消", currentFile = "")
            }
            PendingExtractStore.clear(this@ExtractService)
            postFinalNotification("已取消解压", req.archiveName)
            throw e
        } catch (e: Exception) {
            val msg = friendlyError(e, !req.password.isNullOrEmpty())
            ExtractStatus.update { it.copy(running = false, paused = false, done = false, error = msg, stage = "解压失败") }
            PendingExtractStore.clear(this@ExtractService)
            postFinalNotification("解压失败", msg)
        } finally {
            mainHandler.removeCallbacks(overlaySyncRunnable)
            releaseWakeLock()
            hideOverlayCompat()
            workDir.deleteRecursively()
            outDir.deleteRecursively()
            withContext(NonCancellable) {
                delay(200)
                ServiceCompat.stopForeground(this@ExtractService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun friendlyError(e: Throwable, hadPassword: Boolean): String {
        val raw = (e.message ?: "").trim()
        val lower = raw.lowercase()
        return when {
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
        while (paused) {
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
        val text = if (detail.isNullOrBlank()) "$stage · $p%" else "$stage · $p% · $detail"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_extract)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher_round))
            .setContentTitle(if (paused) "已暂停 $p%" else "压缩包解压 $p%")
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
        private const val ACTION_START = "com.rommel.translator.action.START_EXTRACT"
        private const val ACTION_CANCEL = "com.rommel.translator.action.CANCEL_EXTRACT"
        private const val ACTION_PAUSE = "com.rommel.translator.action.PAUSE_EXTRACT"
        private const val ACTION_OVERLAY_ENABLE = "com.rommel.translator.action.OVERLAY_ENABLE"
        private const val ACTION_OVERLAY_DISABLE = "com.rommel.translator.action.OVERLAY_DISABLE"
        private const val ACTION_OVERLAY_SHOW = "com.rommel.translator.action.OVERLAY_SHOW"
        private const val ACTION_OVERLAY_HIDE = "com.rommel.translator.action.OVERLAY_HIDE"
        private const val ACTION_TEST_NOTIFICATION = "com.rommel.translator.action.TEST_NOTIFICATION"
        private const val EXTRA_NAME = "archive_name"
        private const val EXTRA_FORMAT = "format"
        private const val EXTRA_VOLUMES = "volume_uris"
        private const val EXTRA_PASSWORD = "password"
        private const val EXTRA_TREE = "output_tree"
        private const val EXTRA_FOLDER = "output_folder"
        private const val EXTRA_PARENT = "output_parent"

        fun start(context: Context, request: ExtractRequest) {
            val intent = Intent(context, ExtractService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NAME, request.archiveName)
                putExtra(EXTRA_FORMAT, request.format.name)
                putParcelableArrayListExtra(EXTRA_VOLUMES, ArrayList(request.volumeUris))
                putExtra(EXTRA_PASSWORD, request.password)
                putExtra(EXTRA_TREE, request.outputTreeUri)
                putExtra(EXTRA_FOLDER, request.outputFolderName)
                putExtra(EXTRA_PARENT, request.outputParentDocId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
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
            if (ExtractStatus.state.value.running) {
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

        @Suppress("DEPRECATION")
        private fun parseRequest(intent: Intent): ExtractRequest? {
            val name = intent.getStringExtra(EXTRA_NAME) ?: return null
            val format = intent.getStringExtra(EXTRA_FORMAT)
                ?.let { runCatching { ArchiveFormat.valueOf(it) }.getOrNull() }
                ?: ArchiveFormat.UNKNOWN
            val volumes = intent.getParcelableArrayListExtra<Uri>(EXTRA_VOLUMES) ?: emptyList()
            if (volumes.isEmpty()) return null
            val tree = intent.getParcelableExtra<Uri>(EXTRA_TREE) ?: return null
            val folder = intent.getStringExtra(EXTRA_FOLDER) ?: return null
            return ExtractRequest(
                archiveName = name,
                format = format,
                volumeUris = volumes,
                password = intent.getStringExtra(EXTRA_PASSWORD),
                outputTreeUri = tree,
                outputFolderName = folder,
                outputParentDocId = intent.getStringExtra(EXTRA_PARENT)
            )
        }
    }
}
