package com.newmanhua.app.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.newmanhua.app.MainActivity
import com.newmanhua.app.ai.GenQueue

/** 前台服务：解析/批量生图/导出期间保活，锁屏或切后台不被系统中断；
 *  通知实时显示当前任务进度，并提供暂停/恢复、取消排队与「查看执行状态」入口 */
class GenerationService : Service() {
    companion object {
        private const val CHANNEL_ID = "newmanhua_generation"
        private const val NOTIF_ID = 1001
        const val ACTION_TOGGLE_PAUSE = "com.newmanhua.app.TOGGLE_PAUSE"
        const val ACTION_CANCEL_QUEUED = "com.newmanhua.app.CANCEL_QUEUED"

        /** 并发任务引用计数：多个任务同时执行时服务只启动一次，最后一个任务结束才停服 */
        @Volatile
        private var users = 0

        @Synchronized
        fun acquire(context: Context, text: String = "解析与生图任务进行中") {
            users++
            val i = Intent(context, GenerationService::class.java).putExtra("text", text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        @Synchronized
        fun release(context: Context) {
            if (users > 0) users--
            if (users == 0) context.stopService(Intent(context, GenerationService::class.java))
        }

        /** 任务进度回调时限频刷新通知，锁屏/下拉通知栏均可查看执行情况 */
        @Synchronized
        fun update(context: Context, text: String, bigText: String = "") {
            if (users <= 0) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildNotification(context, text, bigText))
        }

        private fun buildNotification(context: Context, text: String, bigText: String): Notification {
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("open_tasks", true)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val toggleIntent = PendingIntent.getService(
                context, 1,
                Intent(context, GenerationService::class.java).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val cancelIntent = PendingIntent.getService(
                context, 2,
                Intent(context, GenerationService::class.java).setAction(ACTION_CANCEL_QUEUED),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle("漫画故事 · 后台执行中")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause,
                    if (GenQueue.paused) "恢复队列" else "暂停队列", toggleIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消排队", cancelIntent)
            if (bigText.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText("$text\n$bigText"))
            return builder.build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "生成任务", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> {
                GenQueue.paused = !GenQueue.paused
                TaskMonitor.onQueueAction(if (GenQueue.paused) "pause" else "resume")
            }
            ACTION_CANCEL_QUEUED -> {
                GenQueue.cancelRequested = true
                TaskMonitor.onQueueAction("cancel")
            }
            else -> {
                val text = intent?.getStringExtra("text") ?: "解析与生图任务进行中"
                val notification = buildNotification(this, text, TaskMonitor.notificationBigText())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceCompat.startForeground(
                        this, NOTIF_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIF_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }
}
