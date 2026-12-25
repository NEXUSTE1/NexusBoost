package com.nexus.androidoptimizer

import android.app.Application
import com.nexus.androidoptimizer.nexus.NexusNative
import com.nexus.androidoptimizer.system.ShizukuBridge

class NexusOptimizerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NexusNative.ensureInitialized()
        ShizukuBridge.init(this)
    }
}
