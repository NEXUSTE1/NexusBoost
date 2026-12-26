package com.nexus.androidoptimizer.framegen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Ultra-lightweight, Zero-GPU Glassmorphic Floating FPS & Drop Monitor Pill (v3.3).
 *
 * Fixes v3.2 contradiction where low-FPS bypass displayed "(ลื่นแล้ว)" next to "5 FPS":
 * now shows exact honest state (คืน GPU ให้เกม / พักกันร้อน / พักลดโหลด GPU / ลื่นเต็มจอ)
 * with dynamic neon border colors matching live frame health.
 */
class FloatingFpsHud(
    private val context: Context,
    private val onStopRequested: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var pillBg: GradientDrawable? = null
    private var tvFps: TextView? = null
    private var tvBadge: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false
    private var strokePx: Int = 2

    fun show() {
        mainHandler.post { showInternal() }
    }

    fun hide() {
        mainHandler.post { hideInternal() }
    }

    fun updateMetrics(
        realFps: Float?,
        generatedFps: Float?,
        multiplier: Int,
        frameGenActive: Boolean,
        pausedOutsideGame: Boolean = false,
        fpsDropLevel: Int,
        sourceTag: String,
        bypassReason: String = "",
        tempCelsius: Float?,
    ) {
        mainHandler.post {
            if (!attached) return@post
            val fpsView = tvFps ?: return@post
            val badgeView = tvBadge ?: return@post

            val tempPart = if (tempCelsius != null && tempCelsius > 10f) {
                String.format(Locale.US, " • %.0f°C", tempCelsius)
            } else ""

            if (frameGenActive && pausedOutsideGame) {
                badgeView.text = com.nexus.androidoptimizer.ui.NexusLocale.t("⏸ พัก", "⏸ IDLE")
                badgeView.setTextColor(Color.parseColor("#94A3B8"))
                fpsView.text = com.nexus.androidoptimizer.ui.NexusLocale.t("NX3 (นอกเกม • 0% GPU)", "NX3 (Outside Game)") + tempPart
                fpsView.setTextColor(Color.parseColor("#CBD5E1"))
                setPillBorderColor("#5564748B")
                return@post
            }

            if (frameGenActive) {
                val r = realFps?.toInt() ?: 0
                val g = generatedFps?.toInt() ?: r
                fpsView.text = when {
                    bypassReason == NexusFrameGenRenderer.BYPASS_THERMAL && r > 0 ->
                        com.nexus.androidoptimizer.ui.NexusLocale.t("แท้ $r FPS • พักกันร้อน", "Real $r FPS • Thermal") + tempPart
                    (bypassReason == NexusFrameGenRenderer.BYPASS_SMOOTH || sourceTag == "BYPASS") && r > 0 ->
                        com.nexus.androidoptimizer.ui.NexusLocale.t("แท้ $r FPS • เต็มจอแล้ว", "Real $r FPS • Max Hz") + tempPart
                    r > 0 && multiplier > 1 ->
                        "FG ${multiplier}×  $r → $g FPS$tempPart"
                    r > 0 ->
                        com.nexus.androidoptimizer.ui.NexusLocale.t("แท้ $r FPS", "Real $r FPS") + tempPart
                    else ->
                        com.nexus.androidoptimizer.ui.NexusLocale.t("NX3 รอเข้าเกม...", "NX3 Waiting...") + tempPart
                }
            } else {
                val r = realFps?.toInt()
                fpsView.text = if (r != null && r > 0) {
                    val src = if (sourceTag.isNotBlank()) " $sourceTag" else ""
                    "FPS $r$src$tempPart"
                } else {
                    com.nexus.androidoptimizer.ui.NexusLocale.t("พร้อมวัด FPS", "FPS Ready") + tempPart
                }
            }

            when {
                frameGenActive && bypassReason.isEmpty() && multiplier > 1 -> {
                    badgeView.text = "⚡ FG"
                    badgeView.setTextColor(Color.parseColor("#22D3EE"))
                    fpsView.setTextColor(Color.parseColor("#ECFEFF"))
                    setPillBorderColor(if (fpsDropLevel >= 2) "#99FBBF24" else "#9922D3EE")
                }
                fpsDropLevel >= 2 -> {
                    badgeView.text = com.nexus.androidoptimizer.ui.NexusLocale.t("⚠ ตกหนัก", "⚠ DROP")
                    badgeView.setTextColor(Color.parseColor("#FB7185"))
                    fpsView.setTextColor(Color.parseColor("#FFE4E6"))
                    setPillBorderColor("#99FB7185")
                }
                fpsDropLevel == 1 -> {
                    badgeView.text = com.nexus.androidoptimizer.ui.NexusLocale.t("⚠ เฟรมตก", "⚠ DIP")
                    badgeView.setTextColor(Color.parseColor("#FBBF24"))
                    fpsView.setTextColor(Color.parseColor("#FEF3C7"))
                    setPillBorderColor("#99FBBF24")
                }
                else -> {
                    badgeView.text = com.nexus.androidoptimizer.ui.NexusLocale.t("● ลื่น", "● OK")
                    badgeView.setTextColor(Color.parseColor("#00F0A8"))
                    fpsView.setTextColor(Color.parseColor("#ECFDF5"))
                    setPillBorderColor("#8800F0A8")
                }
            }
        }
    }

    private fun setPillBorderColor(hex: String) {
        try {
            pillBg?.setStroke(strokePx, Color.parseColor(hex))
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showInternal() {
        if (attached) return
        val a11y = NexusFrameGenAccessibilityService.instance
        val canDrawOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        if (a11y == null && !canDrawOverlay) return

        val targetWm = a11y?.getOverlayWindowManager()
            ?: (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?: return

        val dp = context.resources.displayMetrics.density
        strokePx = (1.25f * dp).toInt().coerceAtLeast(1)
        val bg = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#E8091121"), Color.parseColor("#E8101C33"))
        ).apply {
            cornerRadius = 20 * dp
            setStroke(strokePx, Color.parseColor("#8800F0A8"))
        }
        pillBg = bg

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((11 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            background = bg
            elevation = 6 * dp
        }

        val badge = TextView(context).apply {
            text = "● NX3"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00F0A8"))
            setPadding(0, 0, (6 * dp).toInt(), 0)
        }

        val fpsText = TextView(context).apply {
            text = "NX3 FPS Monitor..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#ECFDF5"))
        }

        val btnStop = TextView(context).apply {
            text = " ✕ "
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FB7185"))
            setPadding((8 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener { onStopRequested() }
        }

        container.addView(badge)
        container.addView(fpsText)
        container.addView(btnStop)

        val type = when {
            a11y != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = (78 * dp).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        container.setOnTouchListener { _: View, ev: MotionEvent ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = lp.x; startY = lp.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        dragging = true
                        lp.x = startX + dx
                        lp.y = startY + dy
                        try {
                            targetWm.updateViewLayout(container, lp)
                        } catch (_: Throwable) {
                        }
                        true
                    } else false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
                else -> false
            }
        }

        try {
            targetWm.addView(container, lp)
            wm = targetWm
            rootView = container
            tvFps = fpsText
            tvBadge = badge
            layoutParams = lp
            attached = true
        } catch (_: Throwable) {
            attached = false
        }
    }

    private fun hideInternal() {
        if (!attached) return
        try {
            val view = rootView
            if (view != null) wm?.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
        rootView = null
        pillBg = null
        tvFps = null
        tvBadge = null
        layoutParams = null
        wm = null
        attached = false
    }
}
