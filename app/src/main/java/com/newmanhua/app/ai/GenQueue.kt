package com.newmanhua.app.ai

import kotlinx.coroutines.delay

/** 生成队列控制（对齐 web /tasks/pause|resume|cancel-queued）：
 *  暂停后排队中的任务不再启动（已在运行的任务跑完为止）；取消排队后未开始的任务全部跳过，
 *  运行中的继续完成。批量生成（资产图/分镜页图）在每个任务开始前调用 [gate] 检查。 */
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

    fun beginBatch() { activeBatches++ }
    fun endBatch() { activeBatches = maxOf(0, activeBatches - 1) }

    /** 恢复队列并清掉取消标记（新批量开始前调用，避免上次的取消请求影响新一轮） */
    fun reset() {
        cancelRequested = false
    }

    /** 任务启动闸门：暂停时挂起等待；被取消时抛出取消异常（调用方按「已取消排队」记录） */
    suspend fun gate() {
        while (paused) delay(400)
        if (cancelRequested) throw IllegalStateException("已取消排队")
    }
}
