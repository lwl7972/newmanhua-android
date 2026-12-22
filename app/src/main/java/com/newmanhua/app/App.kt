package com.newmanhua.app

import android.app.Application
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.data.Store

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Prompts.init(this)
    }
}
