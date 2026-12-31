package com.kupy.eq

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Native 10-segment Studio Console LED VU Meter.
 * Driven directly at 60fps by Android Visualizer(0) FFT — zero WebView/HTML.
 */
class LedMeterView(context: Context) : View(context) {

    private val segCount = 10
    private val segThresholds = floatArrayOf(-10f, -8f, -6f, -4f, -2f, 0f, 2f, 4f, 6f, 8f)
    private var currentDb = -12f
    private var peakDb = -12f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private val colorOff = Color.parseColor("#2A1B3D")
    private val colorOk = Color.parseColor("#A855F7")
    private val colorWarn = Color.parseColor("#EC4899")
    private val colorHot = Color.parseColor("#F43F97")
    private val colorClip = Color.parseColor("#FF4D6D")

    fun setLevel(db: Float) {
        val clamped = db.coerceIn(-12f, 9f)
        currentDb = currentDb * 0.42f + clamped * 0.58f
        peakDb = maxOf(peakDb - 0.18f, currentDb)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val gap = (w * 0.02f).coerceAtLeast(4f)
        val segW = (w - gap * (segCount - 1)) / segCount
        val radius = (h * 0.22f).coerceAtMost(8f)

        for (i in 0 until segCount) {
            val thr = segThresholds[i]
            val isLit = currentDb >= thr
            val isPeak = !isLit && peakDb >= thr && peakDb < thr + 2.2f

            paint.color = when {
                !isLit && !isPeak -> colorOff
                i >= 9 -> colorClip
                i >= 7 -> colorHot
                i >= 5 -> colorWarn
                else -> colorOk
            }
            paint.alpha = if (isPeak) 180 else 255

            val left = i * (segW + gap)
            rect.set(left, 0f, left + segW, h)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
