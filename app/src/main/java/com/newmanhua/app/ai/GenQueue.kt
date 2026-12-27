package com.newmanhua.app.ai

import com.newmanhua.app.data.Store
import kotlinx.coroutines.CompletableDeferred

/** 生成队列控制（对齐 web /tasks/pause|resume|cancel-queued 与侧栏等待/执行计数）：
 *  暂停后排队中的任务不再启动（已在运行的任务跑完为止）；取消排队后未开始的任务全部跳过，
 *  运行中的继续完成。所有批量与单个生成任务统一在 [gate] 按 settings.taskConcurrent 限流，
 *  共享同一并发池，可同时提交多个任务。所有计数变更均在 slotLock 内原子完成。
 *  排队等待改为「槽位释放/恢复/取消时精确唤醒」的 FIFO 等待队列：百页批量下不再每秒数百次空转轮询。 */
object GenQueue {
    /** 队列暂停（true 时排队任务在 gate 处等待）：恢复时立即唤醒全部等待者 */
    @Volatile
    private var pausedState = false

    var paused: Boolean
        get() = pausedState
        set(value) {
            val toWake: List<CompletableDeferred<Unit>> = synchronized(slotLock) {
                pausedState = value
                if (value) emptyList() else drainAllLocked()
            }
            completeAll(toWake)
        }

    /** 取消排队（true 时未开始的任务在 gate 处抛「已取消排队」）：置位时唤醒全部等待者以便立刻退出 */
    @Volatile
    private var cancelState = false

    var cancelRequested: Boolean
        get() = cancelState
        set(value) {
            val toWake: List<CompletableDeferred<Unit>> = synchronized(slotLock) {
                cancelState = value
                if (value) drainAllLocked() else emptyList()
            }
            completeAll(toWake)
        }

    /** 正在运行的批量批次数量（含独立单任务，供队列控制条判断是否有排队任务可取消） */
    @Volatile
    var activeBatches: Int = 0

    /** 尚未启动的任务数（对齐 web countTasks().queued） */
    @Volatile
    var queued: Int = 0

    /** 正在执行的任务数（对齐 web countTasks().running） */
    @Volatile
    var running: Int = 0

    /** 全局执行槽与计数锁：所有原子增减、闸门判断、唤醒与复位均在锁内完成 */
    private val slotLock = Any()
    private var activeSlots = 0

    /** 等待执行槽的协程等待队列：LinkedHashSet 保持插入顺序，即 FIFO 排队顺序 */
    private val waiters = LinkedHashSet<CompletableDeferred<Unit>>()

    private fun concurrencyLimit(): Int =
        maxOf(1, minOf(6, runCatching { Store.data.settings.taskConcurrent }.getOrDefault(2)))

    /** 仅当全部批次结束时复位计数与取消标记，避免误清仍在执行的批次 */
    private fun resetIfIdleLocked() {
        if (activeBatches == 0) {
            queued = 0
            running = 0
            activeSlots = 0
            cancelState = false
        }
    }

    /** 锁内：按当前空闲槽位数摘出等量等待者（其余继续等待，避免一次性惊群空转）。
     *  只摘除不唤醒，唤醒一律在锁外做，避免持锁期间执行到被唤醒协程的后续业务代码 */
    private fun drainFreeSlotsLocked(): List<CompletableDeferred<Unit>> {
        if (pausedState || cancelState || waiters.isEmpty()) return emptyList()
        val free = concurrencyLimit() - activeSlots
        if (free <= 0) return emptyList()
        val out = ArrayList<CompletableDeferred<Unit>>(free)
        val it = waiters.iterator()
        while (it.hasNext() && out.size < free) {
            out.add(it.next())
            it.remove()
        }
        return out
    }

    /** 锁内：摘出全部等待者（恢复/取消时需要让所有被挂起的任务立刻重新判断状态） */
    private fun drainAllLocked(): List<CompletableDeferred<Unit>> {
        if (waiters.isEmpty()) return emptyList()
        val snapshot = ArrayList<CompletableDeferred<Unit>>(waiters)
        waiters.clear()
        return snapshot
    }

    /** 锁外唤醒，避免在持锁期间执行到被唤醒协程的后续代码 */
    private fun completeAll(list: List<CompletableDeferred<Unit>>) {
        list.forEach { it.complete(Unit) }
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
        if (activeBatches == 0) cancelState = false
    }

    /** 并发上限调高后补唤醒等待者：否则新增的空闲槽要等下一次任务结束才会被用上 */
    fun onConcurrencyChanged() {
        completeAll(synchronized(slotLock) { drainFreeSlotsLocked() })
    }

    /** 任务启动闸门：按全局并发槽限流；暂停时挂起等待；正常返回表示已占用执行槽
     *  （调用方须在 finally 配对 [taskFinished]），被取消时扣减等待数并抛「已取消排队」 */
    suspend fun gate() {
        while (true) {
            // 判定与入队在同一把锁内完成，杜绝「刚判断完空闲就被唤醒」的丢唤醒
            // code: -1 已取消排队 / 1 拿到执行槽 / 0 已入队等待
            val decision: Pair<Int, CompletableDeferred<Unit>?> = synchronized(slotLock) {
                when {
                    cancelState -> {
                        if (queued > 0) queued--
                        Pair(-1, null)
                    }
                    !pausedState && activeSlots < concurrencyLimit() -> {
                        activeSlots++
                        if (queued > 0) queued--
                        running++
                        Pair(1, null)
                    }
                    else -> {
                        val w = CompletableDeferred<Unit>()
                        waiters.add(w)
                        Pair(0, w)
                    }
                }
            }
            val code = decision.first
            if (code == -1) throw IllegalStateException("已取消排队")
            if (code == 1) return
            val w = decision.second ?: continue
            try {
                w.await()
            } finally {
                // 协程被外部取消时也要出队，避免等待队列残留已失效的等待者
                synchronized(slotLock) { waiters.remove(w) }
            }
        }
    }

    fun taskFinished() {
        val toWake: List<CompletableDeferred<Unit>> = synchronized(slotLock) {
            if (activeSlots > 0) activeSlots--
            if (running > 0) running--
            drainFreeSlotsLocked()
        }
        completeAll(toWake)
    }

    /** 将单个独立任务（单页/单资产生图、单页增强）纳入统一队列：
     *  计入等待/执行计数，受全局并发槽、暂停与取消排队控制 */
    suspend fun runSingle(block: suspend () -> Unit) {
        synchronized(slotLock) {
            if (activeBatches == 0) cancelState = false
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
