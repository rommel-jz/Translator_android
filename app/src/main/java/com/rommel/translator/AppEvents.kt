package com.rommel.translator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 简单的应用级事件：回到前台时触发界面刷新 */
object AppEvents {
    private val _resumeTick = MutableStateFlow(0)
    val resumeTick = _resumeTick.asStateFlow()

    fun onResume() {
        _resumeTick.value += 1
    }
}
