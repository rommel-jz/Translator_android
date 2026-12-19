package com.rommel.translator

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.rommel.translator.service.ExtractService
import com.rommel.translator.watch.WatchControl
import com.rommel.translator.watch.WatchInstallOffer
import com.rommel.translator.ui.ExtractScreen
import com.rommel.translator.ui.TranslatorTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
            handleUiIntent(intent)
        }
        setContent {
            TranslatorTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ExtractScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
        handleUiIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // 回到应用前台：隐藏悬浮窗，并触发主界面重新扫描当前文件夹
        AppForegroundState.isForeground = true
        ExtractService.hideOverlay(this)
        AppEvents.onResume()
        WatchControl.checkNow(this)
    }

    override fun onStop() {
        super.onStop()
        // 退到后台：按开关重新显示悬浮窗
        AppForegroundState.isForeground = false
        ExtractService.showOverlay(this)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE
        ) return

        val rawUris = mutableListOf<Uri>()
        when (action) {
            Intent.ACTION_VIEW -> intent.data?.let { rawUris += it }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { rawUris += it }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { rawUris += it }
            }
        }
        // 部分应用（如部分浏览器/网盘）不设置 EXTRA_STREAM，只把 URI 放在 ClipData 里
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { rawUris += it }
            }
        }
        val uris = rawUris.distinct()
        if (uris.isEmpty()) return

        val intentType = intent.type.orEmpty()
        val files = uris.map { uri ->
            val name = incomingFileName(queryDisplayName(uri), uri.lastPathSegment)
            val mime = if (intentType.isNotBlank() && intentType != "*/*") {
                intentType
            } else {
                contentResolver.getType(uri) ?: ""
            }
            IncomingFile(uri, name, mime)
        }
        IncomingFileBus.post(IncomingBatch(files))
    }

    /** 处理桌面快捷方式与“解压完成”通知点击 */
    private fun handleUiIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            IntentExtras.ACTION_SHORTCUT -> {
                val shortcut = intent.getStringExtra(IntentExtras.EXTRA_SHORTCUT) ?: return
                val type = when (shortcut) {
                    "browse" -> UiCommand.BROWSE
                    "recent" -> UiCommand.RECENT_RESULT
                    "folder" -> UiCommand.OPEN_FOLDER
                    else -> return
                }
                UiCommandBus.post(UiCommand(type))
            }
            IntentExtras.ACTION_OPEN_RESULT -> {
                intent.getStringExtra(WatchInstallOffer.EXTRA)?.let { WatchInstallOffer.restore(this, it) }
                val tree = intent.getStringExtra(IntentExtras.EXTRA_RESULT_TREE) ?: return
                val doc = intent.getStringExtra(IntentExtras.EXTRA_RESULT_DOC) ?: return
                UiCommandBus.post(
                    UiCommand(
                        type = UiCommand.OPEN_RESULT,
                        treeUri = tree,
                        docId = doc,
                        title = intent.getStringExtra(IntentExtras.EXTRA_RESULT_TITLE)
                    )
                )
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
