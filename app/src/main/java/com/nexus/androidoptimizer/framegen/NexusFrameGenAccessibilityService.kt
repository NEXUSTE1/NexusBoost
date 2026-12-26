package com.nexus.androidoptimizer.framegen

import android.accessibilityservice.AccessibilityService
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * Optional opt-in Accessibility Service solely used to host a trusted
 * `TYPE_ACCESSIBILITY_OVERLAY` window for 100% full-opacity (`alpha = 1.0`) touch passthrough
 * on Android 12-16 devices during Nexus Real-Time FrameGen.
 *
 * Does NOT read screen content, input text, or accessibility nodes (`canRetrieveWindowContent=false`).
 */
class NexusFrameGenAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally no-op: service is strictly for trusted TYPE_ACCESSIBILITY_OVERLAY touch passthrough
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getOverlayWindowManager(): WindowManager? =
        getSystemService(WINDOW_SERVICE) as? WindowManager

    companion object {
        @Volatile
        var instance: NexusFrameGenAccessibilityService? = null
            private set

        val isConnected: Boolean
            get() = instance != null
    }
}
