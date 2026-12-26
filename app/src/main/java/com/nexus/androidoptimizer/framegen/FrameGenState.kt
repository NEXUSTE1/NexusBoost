package com.nexus.androidoptimizer.framegen

import android.content.Context
import com.nexus.androidoptimizer.ui.NexusLocale.t
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class FrameGenLiveState(
    val active: Boolean = false,
    val multiplier: Int = 2, // 2 = 2x Ultra-Light (default), 3 = 3x, 0 = Auto Smooth (2x..6x)
    val effectiveMultiplier: Int = 1,
    val flowQualityFast: Boolean = false, // FALSE = Crisp 1280p (4x lighter), TRUE = Ultra-Fast 960p
    val realFps: Float = 0f,
    val generatedFps: Float = 0f,
    val p95FrameUs: Long = 16_667L,
    val fpsDropLevel: Int = 0, // 0=smooth, 1=drop, 2=severe drop
    val fpsDropEvents: Int = 0,
    val bypassActive: Boolean = false,
    val bypassReason: String = "", // "", "SMOOTH", "THERMAL", "WAIT_GAME"
    val fullOpacityTrustedMode: Boolean = false,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val gpuPassMs: Float = 0f,
    val statusTh: String = "พร้อมทำงาน • Ultra-Light FrameGen v3.6 (เบากว่าเดิม 4×)",
    val lastErrorTh: String? = null,
)

/**
 * Shared state & user preferences for Nexus v3.6 Ultra-Light Optical-Flow FrameGen
 * and the Zero-Overhead Floating FPS / Drop Monitor HUD.
 */
object FrameGenStateHolder {
    private const val PREFS = "nexus_framegen_prefs"
    private const val KEY_MULT = "fg_multiplier_v36"
    private const val KEY_FAST_FLOW = "fg_fast_flow_v36"
    private const val KEY_HUD_ENABLED = "fg_hud_enabled"

    private val _liveState = MutableStateFlow(FrameGenLiveState())
    val liveState: StateFlow<FrameGenLiveState> = _liveState.asStateFlow()

    fun update(transform: (FrameGenLiveState) -> FrameGenLiveState) {
        _liveState.value = transform(_liveState.value)
    }

    fun resetInactive(
        statusTh: String = t("ปิด FrameGen อยู่ • Ultra-Light v3.6 พร้อมใช้งาน", "FrameGen Off • Ultra-Light v3.6 Ready"),
        errorTh: String? = null
    ) {
        val cur = _liveState.value
        _liveState.value = FrameGenLiveState(
            active = false,
            multiplier = cur.multiplier,
            flowQualityFast = cur.flowQualityFast,
            statusTh = statusTh,
            lastErrorTh = errorTh,
        )
    }

    /** 2 = 2x Ultra-Light (default in v3.6), 3 = 3x, 0 = Auto Smooth (2x..6x). */
    fun getPreferredMultiplier(context: Context): Int {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MULT, 2)
        return when (v) {
            0, 2, 3 -> v
            else -> 2
        }
    }

    fun setPreferredMultiplier(context: Context, mult: Int) {
        val safe = when (mult) {
            0, 2, 3 -> mult
            else -> 2
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MULT, safe).apply()
        update { it.copy(multiplier = safe) }
    }

    /** Default FALSE in v3.6 = Crisp 1280p (2.25x lighter than v3.5 1920p); TRUE = Ultra-Fast 960p! */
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
