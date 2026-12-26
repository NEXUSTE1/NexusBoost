package com.nexus.androidoptimizer.framegen

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class FrameGenLiveState(
    val active: Boolean = false,
    val multiplier: Int = 2,
    val effectiveMultiplier: Int = 1,
    val flowQualityFast: Boolean = false, // Default FALSE = Crisp 1920p Sharp mode!
    val realFps: Float = 0f,
    val generatedFps: Float = 0f,
    val p95FrameUs: Long = 16_667L,
    val fpsDropLevel: Int = 0, // 0=smooth, 1=drop, 2=severe drop
    val fpsDropEvents: Int = 0,
    val bypassActive: Boolean = false,
    val bypassReason: String = "", // "", "SMOOTH", "LOW_FPS", "THERMAL", "GPU_LOAD", "WAIT_GAME"
    val fullOpacityTrustedMode: Boolean = false,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val gpuPassMs: Float = 0f,
    val statusTh: String = "ปิด FrameGen อยู่ (แนะนำใช้ Zero-Lag Native Boost เป็นหลัก)",
    val lastErrorTh: String? = null,
)

/**
 * Shared state & user preferences for Nexus v3.3 Ultra-Light Optical-Flow FrameGen
 * and the Zero-Overhead Floating FPS / Drop Monitor HUD.
 */
object FrameGenStateHolder {
    private const val PREFS = "nexus_framegen_prefs"
    private const val KEY_MULT = "fg_multiplier"
    private const val KEY_FAST_FLOW = "fg_fast_flow_v33"
    private const val KEY_HUD_ENABLED = "fg_hud_enabled"

    private val _liveState = MutableStateFlow(FrameGenLiveState())
    val liveState: StateFlow<FrameGenLiveState> = _liveState.asStateFlow()

    fun update(transform: (FrameGenLiveState) -> FrameGenLiveState) {
        _liveState.value = transform(_liveState.value)
    }

    fun resetInactive(statusTh: String = "ปิด FrameGen อยู่ (ใช้ Zero-Lag Boost ได้เลย)", errorTh: String? = null) {
        val cur = _liveState.value
        _liveState.value = FrameGenLiveState(
            active = false,
            multiplier = cur.multiplier,
            flowQualityFast = cur.flowQualityFast,
            statusTh = statusTh,
            lastErrorTh = errorTh,
        )
    }

    fun getPreferredMultiplier(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MULT, 2).coerceIn(2, 3)

    fun setPreferredMultiplier(context: Context, mult: Int) {
        val safe = mult.coerceIn(2, 3)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MULT, safe).apply()
        update { it.copy(multiplier = safe) }
    }

    /** Default FALSE in v3.3 = Sharp 1920p mode (only ~8% Mali-G57 GPU with new 1-fetch/3-fetch shader!). */
    fun isFastFlowMode(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_FAST_FLOW, false)

    fun setFastFlowMode(context: Context, fast: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FAST_FLOW, fast).apply()
        update { it.copy(flowQualityFast = fast) }
    }

    fun isFloatingHudEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HUD_ENABLED, false)

    fun setFloatingHudEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_HUD_ENABLED, enabled).apply()
    }
}
