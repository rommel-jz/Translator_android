package com.rommel.translator

import com.rommel.translator.archive.ExtractState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 进程内共享的解压进度状态：服务写入，界面订阅 */
object ExtractStatus {
    private val _state = MutableStateFlow(ExtractState())
    val state = _state.asStateFlow()

    fun update(transform: (ExtractState) -> ExtractState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = ExtractState()
    }
}
