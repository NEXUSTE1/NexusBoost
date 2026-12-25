package com.nexus.androidoptimizer.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/**
 * Hardware-accelerated zero-allocation circular OS Smoothness Gauge (0..100).
 */
class SmoothnessGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var displayedScore: Float = 92f
    private var targetScore: Int = 92
    private var statusText: String = "พร้อมทำงาน"
    private var animator: ValueAnimator? = null

    private val arcRect = RectF()
    private val bgTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#1D2942")
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#00E5A0")
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#3300E5A0")
    }
    private val scoreTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#F8FAFC")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#94A3B8")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val statusLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#00E5A0")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun setScore(score: Int, label: String) {
        val clamped = score.coerceIn(0, 100)
        statusText = label
        if (clamped == targetScore && animator == null) {
            invalidate()
            return
        }
        targetScore = clamped
        animator?.cancel()
        animator = ValueAnimator.ofFloat(displayedScore, clamped.toFloat()).apply {
            duration = 420L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                displayedScore = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val size = min(w, h)
        if (size <= 0f) return

        val stroke = size * 0.085f
        bgTrackPaint.strokeWidth = stroke
        progressPaint.strokeWidth = stroke
        glowPaint.strokeWidth = stroke * 1.65f

        val pad = stroke * 1.25f
        val left = (w - size) / 2f + pad
        val top = (h - size) / 2f + pad
        arcRect.set(left, top, left + size - pad * 2f, top + size - pad * 2f)

        val activeColor = scoreColor(displayedScore.toInt())
        progressPaint.color = activeColor
        glowPaint.color = (activeColor and 0x00FFFFFF) or 0x26000000
        statusLabelPaint.color = activeColor

        // 240 degree arc starting from 150 deg (bottom-left) clockwise
        val startAngle = 150f
        val maxSweep = 240f
        val sweep = maxSweep * (displayedScore / 100f).coerceIn(0f, 1f)

        canvas.drawArc(arcRect, startAngle, maxSweep, false, bgTrackPaint)
        if (sweep > 0.5f) {
            canvas.drawArc(arcRect, startAngle, sweep, false, glowPaint)
            canvas.drawArc(arcRect, startAngle, sweep, false, progressPaint)
        }

        val cx = w / 2f
        val cy = h / 2f

        scoreTextPaint.textSize = size * 0.27f
        canvas.drawText(displayedScore.toInt().toString(), cx, cy + size * 0.06f, scoreTextPaint)

        subLabelPaint.textSize = size * 0.072f
        canvas.drawText("NEXUS SMOOTHNESS", cx, cy - size * 0.16f, subLabelPaint)

        statusLabelPaint.textSize = size * 0.085f
        canvas.drawText(statusText, cx, cy + size * 0.22f, statusLabelPaint)
    }

    private fun scoreColor(score: Int): Int = when {
        score >= 85 -> Color.parseColor("#00E5A0")
        score >= 65 -> Color.parseColor("#38BDF8")
        score >= 45 -> Color.parseColor("#F59E0B")
        else -> Color.parseColor("#FB7185")
    }
}
