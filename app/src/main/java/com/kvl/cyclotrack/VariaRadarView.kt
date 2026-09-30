package com.kvl.cyclotrack

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

// Varia reports target range as a 6-bit bucket. The RTL515 detects vehicles
// up to about 140 m away; bucket 63 is the far end of that detectable range.
private const val MAX_RANGE_BUCKET = 63

class VariaRadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private class DotState(
        val vehicleId: Int,
        var range: Int,
        var threatLevel: VariaThreatLevel,
    )

    private val activeDots = mutableListOf<DotState>()

    private val dp = resources.displayMetrics.density
    private val dotRadius = 12f * dp
    private val cornerRadius = 8f * dp

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 50, 205, 50)
        style = Paint.Style.FILL
    }
    private val approachingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 200, 0)
        style = Paint.Style.FILL
    }
    private val fastApproachingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(220, 40, 40)
        style = Paint.Style.FILL
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
    }

    // range=0 (just passed) -> Y=0 (top), max range -> Y=1 (bottom).
    // approaching vehicles move from bottom upward.
    private fun rangeToY(range: Int): Float =
        range.coerceIn(0, MAX_RANGE_BUCKET) / MAX_RANGE_BUCKET.toFloat()

    fun updateRadarData(data: VariaRadarData?) {
        val targets = data?.targets?.takeIf { it.isNotEmpty() }

        if (targets == null) {
            activeDots.clear()
            invalidate()
            return
        }

        val remaining = activeDots.toMutableList()
        val updated = mutableListOf<DotState>()

        for (target in targets) {
            val match = remaining.find { it.vehicleId == target.vehicleId }
            if (match != null) {
                remaining.remove(match)
                match.range = target.range
                match.threatLevel = target.threatLevel
                updated.add(match)
            } else {
                updated.add(DotState(target.vehicleId, target.range, target.threatLevel))
            }
        }

        activeDots.clear()
        activeDots.addAll(updated)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f

        canvas.drawRoundRect(RectF(0f, 0f, w, h), cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(RectF(0f, 0f, w, h), cornerRadius, cornerRadius, outlinePaint)

        if (activeDots.isEmpty()) {
            // Radar active, no threats: small green dot at bottom.
            canvas.drawCircle(cx, h * 0.85f, dotRadius * 0.6f, clearPaint)
            return
        }

        activeDots.forEach { dot ->
            val paint = when (dot.threatLevel) {
                VariaThreatLevel.FAST_APPROACHING -> fastApproachingPaint
                VariaThreatLevel.APPROACHING -> approachingPaint
            }
            val y = (h * rangeToY(dot.range)).coerceIn(dotRadius, h - dotRadius)
            canvas.drawCircle(cx, y, dotRadius, paint)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (dotRadius * 2f + 16f * dp).toInt()
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredWidth, heightMeasureSpec),
        )
    }
}
