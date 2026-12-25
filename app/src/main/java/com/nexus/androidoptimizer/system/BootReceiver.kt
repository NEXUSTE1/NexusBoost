package com.nexus.androidoptimizer.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restores Nexus Auto-Boost service automatically after device reboot when Master Toggle is ON. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val oc = GameOverclockEngine(context)
            if (oc.isAutoBoostEnabled() && oc.isAutoStartOnBoot()) {
                try {
                    NexusAutoBoostService.start(context)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
