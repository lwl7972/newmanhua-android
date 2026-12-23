package com.newmanhua.app.ai

import kotlinx.coroutines.delay

/** 生成队列控制（对齐 web /tasks/pause|resume|cancel-queued 与侧栏等待/执行计数）：
 *  暂停后排队中的任务不再启动（已在运行的任务跑完为止）；取消排队后未开始的任务全部跳过，
 *  运行中的继续完成。批量生成（资产图/分镜页图/批量增强）在每个任务开始前调用 [gate] 检查。 */
object GenQueue {
    /** 队列暂停：true 时排队任务在 gate 处等待 */
    @Volatile
    var paused: Boolean = false

    /** 取消排队：true 时未开始的任务在 gate 处抛「已取消排队」；批量循环据此终止剩余项 */
    @Volatile
    var cancelRequested: Boolean = false

    /** 正在运行的批量批次数量（供队列控制条判断是否有排队任务可取消） */
    @Volatile
    var activeBatches: Int = 0

    /** 尚未启动的任务数（对齐 web countTasks().queued） */
    @Volatile
    var queued: Int = 0

    /** 正在执行的任务数（对齐 web countTasks().running） */
    @Volatile
    var running: Int = 0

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
        }
    }

    /** 恢复队列并清掉取消标记（新批量开始前调用，避免上次的取消请求影响新一轮） */
    fun reset() {
        cancelRequested = false
    }

    /** 任务启动闸门：暂停时挂起等待；正常返回表示已开始执行（调用方须在 finally 配对 [taskFinished]），
     *  被取消时扣减等待数并抛「已取消排队」（调用方无需调用 [taskFinished]） */
    suspend fun gate() {
        while (paused) delay(400)
        if (queued > 0) queued--
        if (cancelRequested) throw IllegalStateException("已取消排队")
        running++
    }

    fun taskFinished() {
        if (running > 0) running--
    }
}
