package com.nexus.androidoptimizer.system

import android.view.Choreographer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.nexus.androidoptimizer.nexus.NexusNative

/**
 * Zero-allocation Choreographer monitor that feeds real UI vsync frame durations
 * directly into Nexus's Lock-Free SPSC Ring Buffer (domain_os.py / libnexus_opt.so).
 * Automatically stops in background so it consumes zero CPU/battery when inactive.
 */
class FramePacingMonitor : DefaultLifecycleObserver, Choreographer.FrameCallback {

    private var active = false
    private var lastFrameNanos = 0L

    override fun onResume(owner: LifecycleOwner) {
        start()
    }

    override fun onPause(owner: LifecycleOwner) {
        stop()
    }

    fun start() {
        if (active) return
        active = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        if (!active) return
        active = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        val prev = lastFrameNanos
        lastFrameNanos = frameTimeNanos
        if (prev > 0L && frameTimeNanos > prev) {
            val deltaUs = (frameTimeNanos - prev) / 1_000L
            // Ignore long pauses (> 500ms) from app switches so metrics stay accurate
            if (deltaUs in 1_000L..500_000L) {
                NexusNative.pushFrameDurationUs(deltaUs)
            }
        }
        Choreographer.getInstance().postFrameCallback(this)
    }
}
