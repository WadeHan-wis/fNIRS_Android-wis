package com.bitn.fnirs.as7341viewer

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class LinePlotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val series = LinkedHashMap<String, MutableList<Float>>()
    private val maxPoints = 300
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeWidth = 2f; textSize = 22f }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(218, 218, 218); strokeWidth = 1f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 30, 30); textSize = 24f }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; typeface = Typeface.DEFAULT_BOLD }
    private val palette = intArrayOf(
        Color.rgb(0, 68, 170),
        Color.rgb(190, 90, 0),
        Color.rgb(10, 95, 56),
        Color.rgb(120, 50, 160),
        Color.rgb(155, 28, 28),
        Color.rgb(30, 58, 138)
    )

    fun setSeriesNames(names: List<String>) {
        series.clear()
        names.forEach { series[it] = mutableListOf() }
        invalidate()
    }

    fun addSample(values: Map<String, Float>) {
        values.forEach { (k, v) ->
            val list = series.getOrPut(k) { mutableListOf() }
            list.add(v)
            if (list.size > maxPoints) list.removeAt(0)
        }
        invalidate()
    }

    fun clear() {
        series.values.forEach { it.clear() }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.WHITE)
        val left = 62f
        val top = 20f
        val right = width - 18f
        val bottom = height - 46f
        if (right <= left || bottom <= top) return

        val allValues = series.values.flatten()
        var yMin = if (allValues.isEmpty()) 0f else allValues.minOrNull() ?: 0f
        var yMax = if (allValues.isEmpty()) 1f else allValues.maxOrNull() ?: 1f
        if (yMin == yMax) { yMin -= 1f; yMax += 1f }
        val pad = max(1f, (yMax - yMin) * 0.08f)
        yMin -= pad
        yMax += pad

        // Draw 8 horizontal grid lines with y-axis labels.
        val horizontalGridLineCount = 8
        for (i in 0 until horizontalGridLineCount) {
            val fraction = i.toFloat() / (horizontalGridLineCount - 1).toFloat()

            // y position from top to bottom
            val y = top + (bottom - top) * fraction

            // grid line
            canvas.drawLine(left, y, right, y, gridPaint)

            // y-axis value, where top = yMax and bottom = yMin
            val value = yMax - (yMax - yMin) * fraction

            // y-axis number beside each horizontal line
            canvas.drawText(formatTick(value), 4f, y + 8f, axisPaint)
        }
        for (i in 0..5) {
            val x = left + (right - left) * i / 5f
            canvas.drawLine(x, top, x, bottom, gridPaint)
        }
        canvas.drawRect(left, top, right, bottom, borderPaint)

        series.entries.forEachIndexed { idx, entry ->
            val vals = entry.value
            if (vals.size >= 2) {
                linePaint.color = palette[idx % palette.size]
                val p = Path()
                vals.forEachIndexed { i, v ->
                    val x = left + (right - left) * i / max(1f, (vals.size - 1).toFloat())
                    val y = bottom - ((v - yMin) / (yMax - yMin)) * (bottom - top)
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                canvas.drawPath(p, linePaint)
            }
        }

        var lx = left + 8f
        val ly = bottom + 30f
        series.keys.forEachIndexed { idx, name ->
            legendPaint.color = palette[idx % palette.size]
            canvas.drawText(name, lx, ly, legendPaint)
            lx += legendPaint.measureText(name) + 24f
        }
    }

    private fun formatTick(v: Float): String {
        val abs = kotlin.math.abs(v)
        return when {
            abs >= 1000f -> "%.0f".format(v)
            abs >= 10f -> "%.1f".format(v)
            else -> "%.2f".format(v)
        }
    }
}
