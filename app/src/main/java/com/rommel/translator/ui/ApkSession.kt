package com.rommel.translator.ui

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import androidx.core.content.IntentCompat
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.CleanupDocuments
import com.rommel.translator.archive.CleanupResult
import com.rommel.translator.archive.InstallCleanup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

internal enum class InstallAction { IGNORE, CONFIRM, KEEP, CLEAN }

internal fun installAction(expected: Int, actual: Int, status: Int): InstallAction = when {
    expected < 0 || actual != expected -> InstallAction.IGNORE
    status == PackageInstaller.STATUS_PENDING_USER_ACTION -> InstallAction.CONFIRM
    status == PackageInstaller.STATUS_SUCCESS -> InstallAction.CLEAN
    else -> InstallAction.KEEP
}

internal suspend fun copyApkToSession(
    input: InputStream, output: OutputStream, size: Long, progress: (Int) -> Unit
) {
    if (size <= 0) throw IOException("安装包为空或无法获取大小")
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    var previous = -1
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        if (copied + count > size) throw IOException("安装包在读取中发生变化")
        output.write(buffer, 0, count)
        copied += count
        val percent = (copied * 100 / size).toInt()
        if (percent != previous) {
            progress(percent)
            previous = percent
        }
    }
    if (copied != size) throw IOException("安装包读取不完整")
}

/** 只给已登记的解压结果创建系统安装会话。普通 APK 和自更新沿用直接打开。 */
internal object ApkSession {
    const val SESSION = "expectedSession"
    const val SOURCE = "source"
    const val BATCH = "batch"
    val confirmation = MutableStateFlow<Intent?>(null)
    val busy = MutableStateFlow(false)
    private val activeSession = AtomicInteger(-1)

    /** 重复回执不应结束另一次安装或直接安装的占用状态。 */
    fun endSession(id: Int) {
        if (id >= 0 && activeSession.compareAndSet(id, -1)) busy.value = false
    }

    fun endConfirmation() = endSession(activeSession.get())
    data class Notice(val message: String, val refresh: Boolean = false)
    val notice = MutableStateFlow<Notice?>(null)

    suspend fun start(context: Context, apk: Uri, registered: Uri, batch: String, progress: (Int) -> Unit) {
        val file = CleanupDocuments.snapshot(context, apk) ?: throw IOException("无法核对安装包")
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(file.size)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        activeSession.set(id)
        var committed = false
        try {
            installer.openSession(id).use { session ->
                val input = context.contentResolver.openInputStream(apk) ?: throw IOException("无法读取安装包")
                input.use {
                    session.openWrite("base.apk", 0, file.size).use { output ->
                        copyApkToSession(it, output, file.size, progress)
                        session.fsync(output)
                    }
                }
                currentCoroutineContext().ensureActive()
                val callback = Intent(context, InstallStatusReceiver::class.java)
                    .putExtra(SESSION, id).putExtra(SOURCE, registered.toString()).putExtra(BATCH, batch)
                // 系统需要向回调填入状态和确认界面，接收器只允许显式应用内访问。
                val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val result = PendingIntent.getBroadcast(context, id, callback, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
                session.commit(result.intentSender)
                committed = true
            }
        } finally {
            if (!committed) {
                runCatching { installer.abandonSession(id) }
                endSession(id)
            }
        }
    }

    private fun receipts(context: Context) =
        context.getSharedPreferences("confirmed_apk_installs", Context.MODE_PRIVATE)

    fun hasReceipts(context: Context) = receipts(context).all.isNotEmpty()

    fun confirmed(context: Context, source: String, batch: String) {
        receipts(context).edit().putString(source, batch).apply()
    }

    /** 成功回执先落盘。只有解压服务在两次 runExtract 之间能同步移除已清理的结果。 */
    @Synchronized
    fun processConfirmed(context: Context, betweenItems: ((String) -> Unit)? = null) {
        fun writing() = betweenItems == null && ExtractStatus.state.value.running
        val store = receipts(context)
        for ((source, batch) in store.all) {
            if (writing()) return
            val apk = Uri.parse(source)
            if (batch is String && InstallCleanup.batchId(context, apk) == batch) {
                val outcome = runCatching {
                    InstallCleanup.finish(context, apk, batch, confirmed = true, betweenItems = betweenItems)
                }.getOrNull()
                if (outcome == CleanupResult.Keep && writing()) return
                notice.value = when (outcome) {
                    null -> Notice("自动清理中断，请检查剩余文件")
                    CleanupResult.Keep -> Notice("安装成功，但无法核对清单或文件已变化，已保留文件")
                    CleanupResult.Unavailable -> Notice("暂时无法读取安装包，请恢复文件夹权限后到设置中重试清理")
                    is CleanupResult.Wait -> Notice("还有 ${outcome.remaining} 个 APK 待安装，暂不清理")
                    is CleanupResult.Done -> Notice(
                        when {
                            outcome.retryState != null && outcome.kept == 0 -> "文件已清理，剩余空目录可到设置中重试清理"
                            outcome.retryState != null -> "已清理 ${outcome.deleted} 个，保留 ${outcome.kept} 个，可到设置中重试清理"
                            outcome.kept > 0 -> "已清理 ${outcome.deleted} 个文件，另有 ${outcome.kept} 个文件保留"
                            else -> "安装成功，已清理 ${outcome.deleted} 个文件"
                        },
                        refresh = true
                    )
                }
            }
            store.edit().remove(source).apply()
        }
    }
}

class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(ApkSession.SESSION, -1)
        val action = installAction(
            id,
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        )
        when (action) {
            InstallAction.IGNORE -> return
            InstallAction.CONFIRM -> {
                val request = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (request != null) ApkSession.confirmation.value = request
                else {
                    ApkSession.endSession(id)
                    ApkSession.notice.value = ApkSession.Notice("系统未提供安装确认界面，文件已保留")
                }
            }
            InstallAction.KEEP -> {
                ApkSession.endSession(id)
                ApkSession.notice.value = ApkSession.Notice("安装取消或失败，没有清理解压结果")
            }
            InstallAction.CLEAN -> {
                val source = intent.getStringExtra(ApkSession.SOURCE) ?: return ApkSession.endSession(id)
                val batch = intent.getStringExtra(ApkSession.BATCH) ?: return ApkSession.endSession(id)
                val app = context.applicationContext
                ApkSession.confirmed(app, source, batch)
                val receipt = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        ApkSession.processConfirmed(app)
                    } finally {
                        ApkSession.endSession(id)
                        receipt.finish()
                    }
                }
            }
        }
    }
}
