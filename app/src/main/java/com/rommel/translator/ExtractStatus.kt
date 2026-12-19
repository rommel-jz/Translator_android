package com.rommel.translator

import com.rommel.translator.archive.ExtractState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 进程内共享的解压进度状态：服务写入，界面订阅 */
object ExtractStatus {
    private val _state = MutableStateFlow(ExtractState())
    val state = _state.asStateFlow()

    /** 手动提交、监听和进程重建共用入口。清单已写入但服务尚未接管时也不能重复启动。 */
    internal fun reserve(recovering: Boolean = false): Boolean {
        val old = _state.value
        val stage = if (recovering) "正在恢复解压队列" else "正在保存解压队列"
        return !old.running && _state.compareAndSet(old, ExtractState(running = true, stage = stage))
    }

    fun update(transform: (ExtractState) -> ExtractState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = ExtractState()
    }
}
