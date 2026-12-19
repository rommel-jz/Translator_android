package com.rommel.translator.service

import android.content.Context
import android.widget.Toast
import com.rommel.translator.ExtractStatus
import com.rommel.translator.archive.ExtractRequest
import com.rommel.translator.prefs.PendingExtractStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class TaskRow(
    val id: String, val name: String, val status: String, val running: Boolean = false,
    val waiting: Boolean = false, val canControl: Boolean = false
)

/** 游标及其之前的项目不能移动，失败重试和恢复使用的下标才能保持不变。 */
internal fun <T> editWaiting(items: List<T>, cursor: Int, index: Int, delta: Int?): List<T>? {
    if (index !in items.indices || index <= cursor) return null
    val copy = items.toMutableList()
    val item = copy.removeAt(index)
    if (delta != null) {
        val target = index + delta
        if (delta !in listOf(-1, 1) || target !in items.indices || target <= cursor) return null
        copy.add(target, item)
    }
    return copy
}

@OptIn(ExperimentalCoroutinesApi::class)
internal object TaskQueue {
    private data class Slot(val request: ExtractRequest, val id: String = UUID.randomUUID().toString()) {
        fun row(text: String, active: Boolean = false, waiting: Boolean = false) =
            TaskRow(id, request.archiveName, text, active, waiting, active && !skip && !finalizing)
    }
    private var batchId = ""
    private var cursor = 0
    private var slots = emptyList<Slot>()
    private var requests = emptyList<ExtractRequest>()
    private var recent = emptyList<TaskRow>()
    private val rows = MutableStateFlow(emptyList<TaskRow>())
    val state = rows.asStateFlow()
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val edits = CoroutineScope(SupervisorJob() + dispatcher)
    private var manual = false
    private var finalizing = false
    @Volatile private var skip = false

    private fun publish() {
        rows.value = buildList {
            for (i in cursor until slots.size) {
                add(if (i == cursor) slots[i].row(when {
                    skip -> "正在取消"
                    finalizing -> "核对完成，正在收尾"
                    else -> "解压中"
                }, active = true)
                    else slots[i].row("等待中", waiting = true))
            }
            addAll(recent)
        }
        if (slots.isNotEmpty()) ExtractStatus.update { it.copy(batchTotal = slots.size) }
    }

    @Synchronized fun open(id: String, batch: PendingExtractStore.Batch) {
        batchId = id
        manual = !batch.retry && batch.requests.none { it.watchToken != null }
        finalizing = false
        cursor = batch.progress.completed
        requests = batch.requests
        slots = requests.map { Slot(it) }
        skip = false
        publish()
    }

    /** 在同一把锁内完成交接。最后一项结束后，追加只能启动新队列。 */
    @Synchronized fun advance(id: String, status: String): List<ExtractRequest> {
        check(id == batchId)
        recent = (listOf(slots[cursor++].row(status)) + recent).take(50)
        finalizing = false
        skip = false
        publish()
        return requests
    }

    @Synchronized fun close(id: String, cancelled: Boolean) {
        if (id != batchId) return
        if (cancelled) recent = (slots.drop(cursor).take(50).map { it.row("已取消") } + recent).take(50)
        batchId = ""
        slots = emptyList()
        requests = emptyList()
        cursor = 0
        skip = false
        publish()
    }

    fun checkCancellation() {
        if (skip) throw CancellationException("已取消当前任务")
    }

    /** 一旦交给清理模块，不能再将已产出结果的单项记为取消。 */
    @Synchronized fun finishWriting() {
        checkCancellation()
        finalizing = true
        publish()
    }

    /** 解码器可能在收到取消时同时报错。按同一把锁内已经确认的取消决定结果，禁止迟到的取消改写失败项。 */
    @Synchronized fun finishFailure(): Boolean {
        finalizing = true
        return skip
    }

    private fun change(context: Context, action: (Context) -> Boolean) {
        val app = context.applicationContext
        edits.launch {
            if (!synchronized(TaskQueue) { action(app) }) withContext(Dispatchers.Main) {
                Toast.makeText(app, "任务状态已变化或无法保存，请检查任务中心", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun replace(context: Context, next: List<Slot>): Boolean {
        val updated = next.map { it.request }
        if (!PendingExtractStore.updateRequests(context, batchId, updated)) return false
        slots = next
        requests = updated
        return true
    }

    suspend fun append(context: Context, added: List<ExtractRequest>): String? {
        val id = PendingExtractStore.currentId(context)
        return withContext(dispatcher) {
            synchronized(TaskQueue) {
                when {
                    id != batchId || cursor !in slots.indices -> "队列已变化，请重新提交"
                    !manual -> "请等待下载监听或失败重试任务结束，再开始手动解压"
                    added.isEmpty() || !replace(context, slots + added.map { Slot(it) }) -> "无法保存队列，请重试"
                    else -> { publish(); null }
                }
            }
        }
    }

    fun move(context: Context, id: String, delta: Int) = edit(context, id, delta)
    fun cancel(context: Context, id: String) = edit(context, id, null)

    private fun edit(context: Context, id: String, delta: Int?) = change(context) { app ->
        val index = slots.indexOfFirst { it.id == id }
        if (index == cursor && delta == null) {
            if (finalizing || skip || !PendingExtractStore.cancelCurrent(app, batchId, cursor)) return@change false
            skip = true
        } else {
            val next = editWaiting(slots, cursor, index, delta) ?: return@change false
            val row = slots[index]
            if (!replace(app, next)) return@change false
            if (delta == null) recent = (listOf(row.row("已取消排队")) + recent).take(50)
        }
        publish()
        true
    }
}
