package com.nexus.androidoptimizer

import android.app.Application
import com.nexus.androidoptimizer.nexus.NexusNative

class NexusOptimizerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NexusNative.ensureInitialized()
    }
}
