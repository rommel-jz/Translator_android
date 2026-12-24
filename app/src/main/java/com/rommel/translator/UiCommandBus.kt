package com.rommel.translator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一次性界面指令（由通知、桌面快捷方式、系统返回等触发） */
data class UiCommand(
    val type: String,
    val treeUri: String? = null,
    val docId: String? = null,
    val title: String? = null
) {
    companion object {
        const val BROWSE = "browse"
        const val OPEN_FOLDER = "open_folder"
        const val RECENT_RESULT = "recent_result"
        const val OPEN_RESULT = "open_result"
    }
}

/** 外部入口（通知、桌面快捷方式）使用的 action 与 extra 名称 */
object IntentExtras {
    const val ACTION_PASSWORD = "com.rommel.translator.action.ARCHIVE_PASSWORD"
    const val ACTION_SHORTCUT = "com.rommel.translator.action.SHORTCUT"
    const val ACTION_OPEN_RESULT = "com.rommel.translator.action.OPEN_RESULT"
    const val EXTRA_SHORTCUT = "shortcut"
    const val EXTRA_RESULT_TREE = "result_tree"
    const val EXTRA_RESULT_DOC = "result_doc"
    const val EXTRA_RESULT_TITLE = "result_title"
}

object UiCommandBus {
    private val _command = MutableStateFlow<UiCommand?>(null)
    val command = _command.asStateFlow()

    fun post(cmd: UiCommand) {
        _command.value = cmd
    }

    fun clear() {
        _command.value = null
    }
}
