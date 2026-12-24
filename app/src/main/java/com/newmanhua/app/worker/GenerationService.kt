package com.newmanhua.app.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat

/** 前台服务：解析/批量生图/导出期间保活，锁屏或切后台不被系统中断 */
class GenerationService : Service() {
    companion object {
        private const val CHANNEL_ID = "newmanhua_generation"
        private const val NOTIF_ID = 1001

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
        val text = intent?.getStringExtra("text") ?: "解析与生图任务进行中"
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("漫画故事")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_ID, notification)
        }
        return START_NOT_STICKY
    }
}
