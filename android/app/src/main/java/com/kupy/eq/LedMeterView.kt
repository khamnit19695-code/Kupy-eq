package com.kupy.eq

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Native 10-segment Studio Console LED VU Meter (-10 to +8 dB scale).
 * - Fast attack, smooth release, true silence (all LEDs OFF)
 * - 1-LED peak hold with smooth decay
 * - Zero WebView/HTML — driven directly by Android Visualizer(0) AS_PLAYED waveform/FFT
 */
class LedMeterView(context: Context) : View(context) {

    private val segCount = 10
    private val segThresholds = floatArrayOf(-10f, -8f, -6f, -4f, -2f, 0f, 2f, 4f, 6f, 8f)
    private var currentDb = -60f
    private var peakDb = -60f
    private var peakHoldFrames = 0

    private val attackCoef = 0.68f
    private val releaseCoef = 0.22f
    private val peakDecayDb = 0.40f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private val colorOff = Color.parseColor("#2A1B3D")
    private val colorOk = Color.parseColor("#A855F7")
    private val colorWarn = Color.parseColor("#EC4899")
    private val colorHot = Color.parseColor("#F43F97")
    private val colorClip = Color.parseColor("#FF4D6D")

    fun setLevel(rawDb: Float) {
        val target = rawDb.coerceIn(-60f, 12f)
        val coef = if (target > currentDb) attackCoef else releaseCoef
        currentDb += (target - currentDb) * coef

        // Snap to silence floor so LEDs turn completely off when audio stops
        if (target <= -45f && currentDb < -15f) {
            currentDb = -60f
        }

        if (currentDb >= peakDb) {
            peakDb = currentDb
            peakHoldFrames = 14
        } else if (peakHoldFrames > 0) {
            peakHoldFrames--
        } else {
            peakDb = maxOf(currentDb, peakDb - peakDecayDb)
        }
        postInvalidateOnAnimation()
    }

    private fun dbToLitCount(dbVu: Float): Int {
        var count = 0
        for (i in 0 until segCount) {
            if (dbVu >= segThresholds[i] - 0.5f) {
                count = i + 1
            }
        }
        return count
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val lit = dbToLitCount(currentDb)
        val peakCount = dbToLitCount(peakDb)
        val peakIdx = if (peakCount >= 1) peakCount - 1 else -1

        val gap = (w * 0.018f).coerceAtLeast(3f)
        val segW = (w - gap * (segCount - 1)) / segCount
        val radius = (h * 0.24f).coerceAtMost(7f)

        for (i in 0 until segCount) {
            val isLit = i < lit
            val isPeak = !isLit && i == peakIdx && peakDb >= -10.5f

            paint.color = when {
                !isLit && !isPeak -> colorOff
                i >= 9 -> colorClip
                i >= 7 -> colorHot
                i >= 5 -> colorWarn
                else -> colorOk
            }
            paint.alpha = if (isPeak) 190 else 255

            val left = i * (segW + gap)
            rect.set(left, 0f, left + segW, h)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
