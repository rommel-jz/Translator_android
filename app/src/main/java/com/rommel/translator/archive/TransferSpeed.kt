package com.rommel.translator.archive

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.exp

/** 只保留上次采样和一个平滑均值。计时由调用方提供，使用单调时钟。 */
internal class TransferSpeed {
    private var lastMs = -1L
    private var lastBytes = 0L
    private var lastTotal = 0L
    private var speed = 0.0

    data class Reading(val bytesPerSecond: Long, val secondsLeft: Long?) {
        fun label(): String {
            val rate = if (bytesPerSecond < 1024 * 1024) {
                "${(bytesPerSecond / 1024).coerceAtLeast(1)} KB/s"
            } else String.format(Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1048576.0)
            val seconds = secondsLeft ?: return rate
            val duration = when {
                seconds < 60 -> "$seconds 秒"
                seconds < 3600 -> "${seconds / 60} 分" + if (seconds % 60 == 0L) "" else " ${seconds % 60} 秒"
                else -> "${seconds / 3600} 小时 ${seconds % 3600 / 60} 分"
            }
            return "$rate · 本阶段剩余约 $duration"
        }
    }

    fun reset() {
        lastMs = -1L
        speed = 0.0
    }

    fun sample(bytes: Long, total: Long, nowMs: Long): Reading? {
        if (lastMs < 0 || bytes < lastBytes || total != lastTotal || nowMs < lastMs) {
            lastMs = nowMs
            lastBytes = bytes
            lastTotal = total
            speed = 0.0
            return null
        }
        val elapsed = nowMs - lastMs
        if (elapsed < 750 || bytes == lastBytes) return null
        val current = (bytes - lastBytes).toDouble() * 1000 / elapsed
        val weight = if (speed == 0.0) 1.0 else 1.0 - exp(-elapsed / 3000.0)
        speed += (current - speed) * weight
        lastBytes = bytes
        lastMs = nowMs
        val remaining = if (total > bytes) ceil((total - bytes) / speed).toLong() else null
        return Reading(speed.toLong().coerceAtLeast(1), remaining)
    }
}
