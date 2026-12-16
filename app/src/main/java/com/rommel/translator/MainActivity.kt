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
import com.rommel.translator.ui.ExtractScreen
import com.rommel.translator.ui.TranslatorTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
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
    }

    override fun onStart() {
        super.onStart()
        // 回到应用前台：隐藏悬浮窗，并触发主界面重新扫描当前文件夹
        AppForegroundState.isForeground = true
        ExtractService.hideOverlay(this)
        AppEvents.onResume()
    }

    override fun onStop() {
        super.onStop()
        // 退到后台：按开关重新显示悬浮窗
        AppForegroundState.isForeground = false
        ExtractService.showOverlay(this)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_SEND) return
        val rawUri: Uri? = if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } else {
            intent.data
        }
        val uri = rawUri ?: return
        val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "共享文件"
        val mime = intent.type ?: contentResolver.getType(uri) ?: ""
        IncomingFileBus.post(IncomingFile(uri, name, mime))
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
