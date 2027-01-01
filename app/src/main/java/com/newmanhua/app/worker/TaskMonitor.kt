package com.newmanhua.app.worker

import android.app.NotificationManager
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import com.newmanhua.app.ai.GenQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.CoroutineContext

/** 后台任务执行记录（进程内实时订阅 + 历史落盘，冷启动仍可查看上次执行情况） */
@Serializable
data class TaskRecord(
    val id: String = "",
    val name: String = "",
    val startedAt: Long = 0L,
    val endedAt: Long = 0L,
    val status: String = "running", // running | done | failed | cancelled | interrupted
    val progress: String = "",
    val error: String = "",
)

/** 全局任务状态中心：任务跑在应用级作用域，切后台/锁屏/界面重建不中断；
 *  进度统一汇入此处，驱动前台通知与 App 内「执行状态」面板 */
object TaskMonitor {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val persistLock = Any()
    // DateTimeFormatter 不可变且线程安全，避免 SimpleDateFormat 跨线程并发与可空告警
    private val fmtTime = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())
    private val fmtFull = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    /** 协程上下文元素：把每个任务的 id 绑定到其协程树，确保并发任务进度不串台。
     *  用 ThreadContextElement 在每次线程切换时同步 ThreadLocal，兼容非挂起的 onProgress 回调 */
    private val taskIdLocal = ThreadLocal<String>()
    private class TaskIdContextElement(val id: String) : kotlinx.coroutines.ThreadContextElement<String?> {
        override val key: CoroutineContext.Key<TaskIdContextElement> = Key
        companion object Key : CoroutineContext.Key<TaskIdContextElement>
        override fun updateThreadContext(context: CoroutineContext): String? {
            val prev = taskIdLocal.get()
            taskIdLocal.set(id)
            return prev
        }
        override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
            if (oldState == null) taskIdLocal.remove() else taskIdLocal.set(oldState)
        }
    }

    fun taskContext(id: String): CoroutineContext = TaskIdContextElement(id)

    private var context: Context? = null
    private var file: File? = null
    private var lastNotifyAt = 0L
    private var lastNotifyText = ""

    /** 正在执行的任务（Compose 可直接订阅） */
    val active = mutableStateListOf<TaskRecord>()
    /** 最近完成/失败/中断的任务，最多 80 条，新在前 */
    val history = mutableStateListOf<TaskRecord>()
    /** 最近进度明细，最多 40 条，新在前 */
    val recentLogs = mutableStateListOf<String>()

    fun init(ctx: Context) {
        context = ctx.applicationContext
        file = File(context!!.filesDir, "task_monitor.json")
        io.launch {
            val f = file ?: return@launch
            runCatching {
                if (f.exists()) {
                    val list = json.decodeFromString<List<TaskRecord>>(f.readText())
                    val now = System.currentTimeMillis()
                    val hadRunning = list.any { it.status == "running" }
                    // 上次进程退出时仍在运行的任务，重启后标记为中断，避免永远显示「执行中」
                    val fixed = list.map {
                        if (it.status == "running") it.copy(
                            status = "interrupted", endedAt = now,
                            progress = "应用重启，任务已中断",
                        ) else it
                    }
                    synchronized(lock) { history.clear(); history.addAll(fixed.take(80)) }
                    if (hadRunning) persist()
                }
            }.onFailure { runCatching { f.delete() } }
        }
    }

    fun start(name: String): String {
        val id = "${System.currentTimeMillis()}_${(0..9999).random()}"
        val rec = TaskRecord(id = id, name = name, startedAt = System.currentTimeMillis(), status = "running")
        synchronized(lock) {
            active.add(rec)
            addLog("开始：$name")
        }
        pushNotification(force = true)
        return id
    }

    /** 由各页 onProgress 统一调用：优先按当前协程绑定的 taskId 归属，无绑定时才回退到最近活跃任务 */
    fun report(text: String) {
        if (text.isBlank()) return
        val id = taskIdLocal.get() ?: synchronized(lock) { active.lastOrNull()?.id }
        if (id != null) progress(id, text)
    }

    /** 上一条日志的「同类」指纹：只把数字抹掉的文本。心跳这类每分钟重复的行据此原位刷新，
     *  不再一条条往上堆（用户反馈日志太长）。 */
    private var lastLogKey = ""
    private var lastLogOwner = ""

    fun progress(id: String, text: String) {
        if (text.isBlank()) return
        synchronized(lock) {
            val i = active.indexOfFirst { it.id == id }
            if (i < 0) return
            active[i] = active[i].copy(progress = text)
            val key = text.replace(Regex("[0-9]+"), "#")
            if (key == lastLogKey && lastLogOwner == id && recentLogs.isNotEmpty()) {
                // 同一类进度（如「仍在生成…已等待 4 分钟」）只刷新最上面那条，不新增行
                recentLogs[0] = "${fmtTime.format(LocalDateTime.now())}  ${text.take(160)}"
            } else {
                addLog(text)
                lastLogKey = key
                lastLogOwner = id
            }
        }
        pushNotification(force = false)
    }

    fun finish(id: String, ok: Boolean, msg: String) {
        val rec = synchronized(lock) {
            val i = active.indexOfFirst { it.id == id }
            if (i < 0) return
            val r = active.removeAt(i)
            val status = when {
                msg.startsWith("已取消") -> "cancelled"
                ok -> "done"
                else -> "failed"
            }
            val result = msg.ifBlank { if (ok) "已完成" else "失败" }
            addLog("${r.name}：$result")
            r.copy(status = status, endedAt = System.currentTimeMillis(), progress = result,
                error = if (ok) "" else msg.take(300))
        }
        synchronized(lock) {
            history.add(0, rec)
            while (history.size > 80) history.removeAt(history.lastIndex)
        }
        persist()
        pushNotification(force = true)
    }

    fun clearHistory() {
        synchronized(lock) { history.clear(); recentLogs.clear() }
        persist()
    }

    /** 前台通知展示文本：任务名 + 最新进度，多项并发时显示项数与最新一条 */
    fun notificationText(): String {
        val snapshot = synchronized(lock) { active.toList() }
        if (snapshot.isEmpty()) return "任务已结束"
        val latest = snapshot.last().progress.ifBlank { "处理中…" }
        return if (snapshot.size == 1) "${snapshot.single().name}：$latest"
        else "${snapshot.size} 项任务执行中 · $latest"
    }

    fun notificationBigText(): String {
        val lines = synchronized(lock) { recentLogs.take(5).toList() }
        return lines.joinToString("\n")
    }

    fun formatTime(ms: Long, full: Boolean = false): String =
        if (ms <= 0L) "" else (if (full) fmtFull else fmtTime)
            .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime())

    private fun addLog(text: String) {
        lastLogKey = ""; lastLogOwner = ""
        recentLogs.add(0, "${fmtTime.format(LocalDateTime.now())}  ${text.take(160)}")
        while (recentLogs.size > 40) recentLogs.removeAt(recentLogs.lastIndex)
    }

    private fun pushNotification(force: Boolean) {
        val ctx = context ?: return
        val now = System.currentTimeMillis()
        val text = notificationText()
        synchronized(lock) {
            if (!force && now - lastNotifyAt < 400L) return
            if (!force && text == lastNotifyText) return
            lastNotifyAt = now
            lastNotifyText = text
        }
        GenerationService.update(ctx, text, notificationBigText())
    }

    private fun persist() {
        val f = file ?: return
        val snapshot = synchronized(lock) { history.take(80).toList() }
        io.launch {
            synchronized(persistLock) {
                runCatching {
                    val tmp = File(f.parentFile, "task_monitor.tmp")
                    tmp.writeText(json.encodeToString(snapshot))
                    if (!tmp.renameTo(f)) {
                        f.writeText(tmp.readText())
                        tmp.delete()
                    }
                }
            }
        }
    }

    /** 供通知栏操作暂停/恢复/取消排队后即时刷新通知文案 */
    fun onQueueAction(action: String) {
        val text = when (action) {
            "pause" -> "AI 队列已暂停"
            "resume" -> "AI 队列已恢复"
            else -> "已请求取消排队"
        }
        val title = synchronized(lock) {
            addLog(text)
            if (active.isEmpty()) text else notificationText()
        }
        context?.let { GenerationService.update(it, title, notificationBigText()) }
    }
}
