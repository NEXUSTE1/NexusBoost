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
 * Ultra-lightweight draggable Floating FPS & FPS-Drop Monitor Pill.
 * Displays live REAL FPS -> GEN FPS (when FrameGen is active) or live Shizuku SF/GFX FPS,
 * flashes red/amber immediately on FPS drops, and includes a 1-tap stop button right inside games!
 */
class FloatingFpsHud(
    private val context: Context,
    private val onStopRequested: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var tvFps: TextView? = null
    private var tvBadge: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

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
                badgeView.text = "⏸ พัก"
                badgeView.setTextColor(Color.parseColor("#94A3B8"))
                fpsView.text = "NX3 FG (เข้าเกมเพื่อเริ่ม)$tempPart"
                fpsView.setTextColor(Color.parseColor("#CBD5E1"))
                return@post
            }

            if (frameGenActive) {
                val r = realFps?.toInt() ?: 0
                val g = generatedFps?.toInt() ?: r
                fpsView.text = when {
                    sourceTag == "BYPASS" && r > 0 -> "NX3 แท้ $r FPS (ลื่นแล้ว)$tempPart"
                    r > 0 -> "NX3 FG ${multiplier}×  $r → $g FPS$tempPart"
                    else -> "NX3 FG ${multiplier}×  รอภาพเกม...$tempPart"
                }
            } else {
                val r = realFps?.toInt()
                fpsView.text = if (r != null && r > 0) {
                    val src = if (sourceTag.isNotBlank()) " [$sourceTag]" else ""
                    "FPS $r$src$tempPart"
                } else {
                    "FPS รอจับเกม...$tempPart"
                }
            }

            when (fpsDropLevel) {
                2 -> {
                    badgeView.text = "⚠ ตกหนัก"
                    badgeView.setTextColor(Color.parseColor("#FF6B6B"))
                    fpsView.setTextColor(Color.parseColor("#FFB4B4"))
                }
                1 -> {
                    badgeView.text = "⚠ เฟรมตก"
                    badgeView.setTextColor(Color.parseColor("#FBBF24"))
                    fpsView.setTextColor(Color.parseColor("#FDE68A"))
                }
                else -> {
                    badgeView.text = if (frameGenActive) "● FG" else "● ลื่น"
                    badgeView.setTextColor(Color.parseColor("#34D399"))
                    fpsView.setTextColor(Color.parseColor("#ECFDF5"))
                }
            }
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
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (8 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0D1420"))
                cornerRadius = 18 * dp
                setStroke((1 * dp).toInt(), Color.parseColor("#6634D399"))
            }
        }

        val badge = TextView(context).apply {
            text = "● NX3"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#34D399"))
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
            setTextColor(Color.parseColor("#FF6B6B"))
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

        // Smooth drag-to-reposition pill so it never blocks game controls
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
        tvFps = null
        tvBadge = null
        layoutParams = null
        wm = null
        attached = false
    }
}
