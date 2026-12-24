package com.newmanhua.app.ai

import com.newmanhua.app.data.Store
import kotlinx.coroutines.delay

/** 生成队列控制（对齐 web /tasks/pause|resume|cancel-queued 与侧栏等待/执行计数）：
 *  暂停后排队中的任务不再启动（已在运行的任务跑完为止）；取消排队后未开始的任务全部跳过，
 *  运行中的继续完成。所有批量与单个生成任务统一在 [gate] 按 settings.taskConcurrent 限流，
 *  共享同一并发池，可同时提交多个任务。所有计数变更均在 slotLock 内原子完成。 */
object GenQueue {
    /** 队列暂停：true 时排队任务在 gate 处等待 */
    @Volatile
    var paused: Boolean = false

    /** 取消排队：true 时未开始的任务在 gate 处抛「已取消排队」 */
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

    /** 全局执行槽与计数锁：所有原子增减、闸门判断与复位均在锁内完成 */
    private val slotLock = Any()
    private var activeSlots = 0

    private fun concurrencyLimit(): Int =
        maxOf(1, minOf(6, runCatching { Store.data.settings.taskConcurrent }.getOrDefault(2)))

    /** 仅当全部批次结束时复位计数与取消标记，避免误清仍在执行的批次 */
    private fun resetIfIdleLocked() {
        if (activeBatches == 0) {
            queued = 0
            running = 0
            activeSlots = 0
            cancelRequested = false
        }
    }

    fun beginBatch(total: Int = 0) = synchronized(slotLock) {
        activeBatches++
        queued += maxOf(0, total)
    }

    fun endBatch() = synchronized(slotLock) {
        activeBatches = maxOf(0, activeBatches - 1)
        resetIfIdleLocked()
    }

    /** 长篇解析等不占并发槽但支持中途取消的任务：计入「执行中」与活跃批次，便于队列条显示取消按钮 */
    fun beginRunning() = synchronized(slotLock) {
        activeBatches++
        running++
    }

    fun endRunning() = synchronized(slotLock) {
        if (running > 0) running--
        activeBatches = maxOf(0, activeBatches - 1)
        resetIfIdleLocked()
    }

    /** 新批量开始前仅在队列完全空闲时清取消标记，避免误清正在跑批次的取消请求 */
    fun reset() = synchronized(slotLock) {
        if (activeBatches == 0) cancelRequested = false
    }

    /** 任务启动闸门：按全局并发槽限流；暂停时挂起等待；正常返回表示已占用执行槽
     *  （调用方须在 finally 配对 [taskFinished]），被取消时扣减等待数并抛「已取消排队」 */
    suspend fun gate() {
        while (true) {
            val state = synchronized(slotLock) {
                when {
                    cancelRequested -> {
                        if (queued > 0) queued--
                        -1
                    }
                    paused -> 0
                    activeSlots < concurrencyLimit() -> {
                        activeSlots++
                        if (queued > 0) queued--
                        running++
                        1
                    }
                    else -> 0
                }
            }
            if (state == -1) throw IllegalStateException("已取消排队")
            if (state == 1) return
            delay(150)
        }
    }

    fun taskFinished() = synchronized(slotLock) {
        if (activeSlots > 0) activeSlots--
        if (running > 0) running--
    }

    /** 将单个独立任务（单页/单资产生图、单页增强）纳入统一队列：
     *  计入等待/执行计数，受全局并发槽、暂停与取消排队控制 */
    suspend fun runSingle(block: suspend () -> Unit) {
        synchronized(slotLock) {
            if (activeBatches == 0) cancelRequested = false
            queued++
            activeBatches++
        }
        var started = false
        try {
            gate()
            started = true
            block()
        } finally {
            if (started) taskFinished()
            endBatch()
        }
    }
}
