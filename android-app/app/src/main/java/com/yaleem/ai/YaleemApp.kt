package com.yaleem.ai

import android.app.Application
import com.yaleem.ai.core.YaleemNotifier
import com.yaleem.ai.data.MemoryDb

class YaleemApp : Application() {

    override fun onCreate() {
        super.onCreate()
        YaleemNotifier.ensureChannels(this)
        // Touch the database once so the schema exists before any service needs it.
        MemoryDb.get(this)
    }
}
