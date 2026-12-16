package com.rommel.translator

import com.rommel.translator.archive.ExtractState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 进程内共享的解压进度状态：服务写入，界面订阅 */
object ExtractStatus {
    private val _state = MutableStateFlow(ExtractState())
    val state = _state.asStateFlow()

    fun update(transform: (ExtractState) -> ExtractState) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = ExtractState()
    }
}
