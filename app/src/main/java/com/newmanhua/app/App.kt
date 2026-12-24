package com.newmanhua.app

import android.app.Application
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.data.Store
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Prompts.init(this)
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
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 后台/低内存时兜底落盘，覆盖防抖窗口内尚未写盘的改动
        if (level >= TRIM_MEMORY_RUNNING_LOW) Store.flushSync()
    }
}
