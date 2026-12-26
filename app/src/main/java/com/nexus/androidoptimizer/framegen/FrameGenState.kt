package com.nexus.androidoptimizer.framegen

import android.content.Context
import com.nexus.androidoptimizer.ui.NexusLocale.t
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class FrameGenLiveState(
    val active: Boolean = false,
    val multiplier: Int = 0, // 0 = Auto Smooth (2x..6x Always-On), 2 = 2x, 3 = 3x
    val effectiveMultiplier: Int = 1,
    val flowQualityFast: Boolean = false, // FALSE = Crisp 1920p Sharp + Luma Detail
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
    val statusTh: String = "พร้อมทำงาน • Always-On FrameGen v3.5 (ไม่มีตัดรอบเฟรมต่ำ)",
    val lastErrorTh: String? = null,
)

/**
 * Shared state & user preferences for Nexus v3.5 Always-On Crisp Optical-Flow FrameGen
 * and the Zero-Overhead Floating FPS / Drop Monitor HUD.
 */
object FrameGenStateHolder {
    private const val PREFS = "nexus_framegen_prefs"
    private const val KEY_MULT = "fg_multiplier_v35"
    private const val KEY_FAST_FLOW = "fg_fast_flow_v35"
    private const val KEY_HUD_ENABLED = "fg_hud_enabled"

    private val _liveState = MutableStateFlow(FrameGenLiveState())
    val liveState: StateFlow<FrameGenLiveState> = _liveState.asStateFlow()

    fun update(transform: (FrameGenLiveState) -> FrameGenLiveState) {
        _liveState.value = transform(_liveState.value)
    }

    fun resetInactive(
        statusTh: String = t("ปิด FrameGen อยู่ • พร้อมทำงาน Always-On v3.5", "FrameGen Off • Ready for Always-On v3.5"),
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

    /** 0 = Auto Smooth (2x..6x Always-On up to display Hz), 2 = 2x, 3 = 3x. Default = 0 (Auto Smooth). */
    fun getPreferredMultiplier(context: Context): Int {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MULT, 0)
        return when (v) {
            0, 2, 3 -> v
            else -> 0
        }
    }

    fun setPreferredMultiplier(context: Context, mult: Int) {
        val safe = when (mult) {
            2, 3 -> mult
            else -> 0
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MULT, safe).apply()
        update { it.copy(multiplier = safe) }
    }

    /** Default FALSE in v3.5 = Sharp 1920p + Halo-Free Luma Detail Sharpen! */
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
