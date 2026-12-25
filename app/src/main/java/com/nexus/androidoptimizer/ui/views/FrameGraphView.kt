package com.nexus.androidoptimizer.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Hardware-accelerated live Frame-Time waveform chart powered by NexusRing snapshots.
 * Displays frame durations in microseconds against the device's vsync frame budget.
 */
class FrameGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var framesUs: LongArray = LongArray(0)
    private var budgetUs: Long = 16_667L

    private val barRect = RectF()
    private val smoothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5A0")
    }
    private val jankPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
    }
    private val freezePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FB7185")
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24324D")
        strokeWidth = 2f
    }
    private val budgetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 26f
    }

    fun updateFrames(samplesUs: LongArray, targetBudgetUs: Long) {
        framesUs = samplesUs
        budgetUs = if (targetBudgetUs > 1000L) targetBudgetUs else 16_667L
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padTop = 18f
        val padBottom = 14f
        val usableH = (h - padTop - padBottom).coerceAtLeast(10f)
        val maxScaleUs = (budgetUs * 2.5f).coerceAtLeast(35_000f)

        // Subtle baseline & budget target line
        val baselineY = h - padBottom
        canvas.drawLine(0f, baselineY, w, baselineY, gridPaint)

        val budgetRatio = (budgetUs / maxScaleUs).coerceIn(0.1f, 0.9f)
        val budgetY = baselineY - usableH * budgetRatio
        canvas.drawLine(0f, budgetY, w, budgetY, budgetLinePaint)

        val budgetMs = budgetUs / 1000f
        canvas.drawText(String.format("Target %.1f ms", budgetMs), 8f, (budgetY - 6f).coerceAtLeast(22f), labelPaint)

        val count = framesUs.size
        if (count == 0) {
            canvas.drawText("กำลังเก็บข้อมูลเฟรมแบบเรียลไทม์...", 12f, h * 0.55f, labelPaint)
            return
        }

        val slots = 90
        val step = w / slots.toFloat()
        val barW = (step * 0.68f).coerceAtLeast(2f)
        val startSlot = (slots - count).coerceAtLeast(0)
        val jankThresh = budgetUs + 2_500L
        val freezeThresh = budgetUs * 2L

        for (i in 0 until count) {
            val dt = framesUs[i]
            val ratio = (dt.toFloat() / maxScaleUs).coerceIn(0.05f, 1.0f)
            val barH = usableH * ratio
            val x = (startSlot + i) * step
            barRect.set(x, baselineY - barH, x + barW, baselineY)
            val p = when {
                dt > freezeThresh -> freezePaint
                dt > jankThresh -> jankPaint
                else -> smoothPaint
            }
            canvas.drawRoundRect(barRect, 3f, 3f, p)
        }
    }
}
