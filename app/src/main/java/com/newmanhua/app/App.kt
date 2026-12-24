package com.newmanhua.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.data.Store
import com.newmanhua.app.worker.TaskMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class App : Application() {
    companion object {
        /** 应用级任务作用域：与 Activity 生命周期解耦，切后台/锁屏/界面重建时生成任务持续运行 */
        val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Prompts.init(this)
        TaskMonitor.init(this)
        // 限制 Coil 内存/磁盘缓存上限，避免长篇分镜列表（100+ 页高清图）滚动时 OOM
        Coil.setImageLoader(
            ImageLoader.Builder(this)
                .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.12).build() }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(cacheDir, "coil_images"))
                        .maxSizeBytes(96L * 1024 * 1024)
                        .build()
                }
                .build(),
        )
        // 页面退到后台/暂停时立即触发 IO 落盘，覆盖 350ms 防抖窗口内进程被强杀导致的数据丢失
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPaused(activity: Activity) = Store.flushSync()
            override fun onActivityStopped(activity: Activity) = Store.flushSync()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 后台/低内存时兜底落盘，覆盖防抖窗口内尚未写盘的改动
        if (level >= TRIM_MEMORY_RUNNING_LOW) Store.flushSync()
    }
}
