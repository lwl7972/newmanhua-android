package com.newmanhua.app.ai

import com.newmanhua.app.data.Store
import kotlinx.coroutines.delay

/** 生成队列控制（对齐 web /tasks/pause|resume|cancel-queued 与侧栏等待/执行计数）：
 *  暂停后排队中的任务不再启动（已在运行的任务跑完为止）；取消排队后未开始的任务全部跳过，
 *  运行中的继续完成。所有批量与单个生成任务统一在 [gate] 按 settings.taskConcurrent 限流，
 *  共享同一并发池，可同时提交多个任务。 */
object GenQueue {
    /** 队列暂停：true 时排队任务在 gate 处等待 */
    @Volatile
    var paused: Boolean = false

    /** 取消排队：true 时未开始的任务在 gate 处抛「已取消排队」；批量循环据此终止剩余项 */
    @Volatile
    var cancelRequested: Boolean = false

    /** 正在运行的批量批次数量（含独立单任务，供队列控制条判断是否有排队任务可取消） */
    @Volatile
    var activeBatches: Int = 0

    /** 尚未启动的任务数（对齐 web countTasks().queued） */
    @Volatile
    var queued: Int = 0

    /** 正在执行的任务数（对齐 web countTasks().running） */
    @Volatile
    var running: Int = 0

    /** 全局执行槽：所有批量与单任务共享，上限实时读取 settings.taskConcurrent */
    private val slotLock = Any()
    private var activeSlots = 0

    private fun concurrencyLimit(): Int =
        maxOf(1, minOf(6, runCatching { Store.data.settings.taskConcurrent }.getOrDefault(2)))

    fun beginBatch(total: Int = 0) {
        activeBatches++
        queued += total
    }

    fun endBatch() {
        activeBatches = maxOf(0, activeBatches - 1)
        // 最后一批结束时清零残留计数（取消排队/异常退出时可能遗留未启动项）
        if (activeBatches == 0) {
            queued = 0
            running = 0
            cancelRequested = false
        }
    }

    /** 恢复队列并清掉取消标记（新批量开始前调用，避免上次的取消请求影响新一轮） */
    fun reset() {
        cancelRequested = false
    }

    /** 任务启动闸门：按全局并发槽限流；暂停时挂起等待；正常返回表示已占用执行槽
     *  （调用方须在 finally 配对 [taskFinished]），被取消时扣减等待数并抛「已取消排队」 */
    suspend fun gate() {
        while (true) {
            if (cancelRequested) {
                if (queued > 0) queued--
                throw IllegalStateException("已取消排队")
            }
            if (paused) {
                delay(300)
                continue
            }
            val acquired = synchronized(slotLock) {
                if (activeSlots < concurrencyLimit()) {
                    activeSlots++
                    true
                } else false
            }
            if (acquired) {
                if (queued > 0) queued--
                running++
                return
            }
            delay(100)
        }
    }

    fun taskFinished() {
        synchronized(slotLock) { if (activeSlots > 0) activeSlots-- }
        if (running > 0) running--
    }

    /** 将单个独立任务（单页/单资产生图、单页增强）纳入统一队列：
     *  计入等待/执行计数，受全局并发槽、暂停与取消排队控制 */
    suspend fun runSingle(block: suspend () -> Unit) {
        // 仅在队列完全空闲时清掉上一次的取消标记，避免误清正在执行批次的取消请求
        if (activeBatches == 0) cancelRequested = false
        queued++
        activeBatches++
        var started = false
        try {
            gate()
            started = true
            block()
        } finally {
            if (started) taskFinished()
            activeBatches = maxOf(0, activeBatches - 1)
            if (activeBatches == 0) {
                queued = 0
                running = 0
                cancelRequested = false
            }
        }
    }
}
