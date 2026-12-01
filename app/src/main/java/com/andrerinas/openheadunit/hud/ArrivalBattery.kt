package com.andrerinas.openheadunit.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The battery left at the next stop, as MG4Link estimates it for the extra map (#86), on the cluster
 * or in another app's tile. Maps does not send its own figure to the car (checked 2026-12-01: its
 * navigation messages carry distance and time only), so this is the car's battery less the share of
 * the car's range the remaining distance uses.
 */
internal object ArrivalBattery {
    /** A remaining distance older than this is not shown: the guidance stopped or the link dropped. */
    const val FRESH_MS = 30_000L

    /** The density the label's sizes are designed at: the cluster's 65 %, approved on 2026-12-01. */
    const val DESIGN_DENSITY = 104f

    /** Google Maps' dark theme: chip surface, outline and secondary text. */
    const val BACKGROUND = 0xF2202124.toInt()
    const val OUTLINE = 0xFF3C4043.toInt()
    const val SECONDARY = 0xFF9AA0A6.toInt()

    /** Margin from the picture's right and bottom edges, at the design density. */
    const val MARGIN = 6f

    @Volatile private var remainingMeters: Int? = null
    @Volatile private var atMs = 0L

    /** The distance to the next stop, from the phone's navigation position; null when guidance ends. */
    fun onRemaining(meters: Int?, nowMs: Long = SystemClock.elapsedRealtime()) {
        remainingMeters = meters?.takeIf { it >= 0 }
        atMs = nowMs
    }

    /** The remaining distance, if the phone sent one in the last [FRESH_MS]. */
    fun remaining(nowMs: Long = SystemClock.elapsedRealtime()): Int? =
        remainingMeters?.takeIf { nowMs - atMs <= FRESH_MS }

    /** Battery percent at arrival, or null when the car's range is unknown. */
    fun estimate(batteryPercent: Double, rangeKm: Int, remainingMeters: Int): Int? {
        if (rangeKm <= 0 || remainingMeters < 0 || batteryPercent.isNaN()) return null
        val left = batteryPercent * (1.0 - remainingMeters / 1000.0 / rangeKm)
        return left.roundToInt().coerceIn(0, 100)
    }

    /** The label's text now ("≈ 42 %"), or null when the option is off or there is nothing to show. */
    fun text(context: Context): String? {
        val settings = com.andrerinas.openheadunit.App.provide(context).settings
        if (!settings.extraMap || !settings.clusterArrivalBattery) return null
        val meters = remaining() ?: return null
        val car = com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.snapshot()?.takeIf { !it.demo } ?: return null
        val value = estimate(car.batteryPercent, car.rangeKm, meters) ?: return null
        return context.getString(com.andrerinas.openheadunit.R.string.cluster_arrival_value, value)
    }

    /** How much larger than the design the label is drawn, for the density the map is declared at. */
    fun scale(density: Int): Float = density / DESIGN_DENSITY

    /**
     * The label as Maps draws its chips in its dark theme: grey surface, thin outline, fully rounded,
     * the "≈" in Maps' secondary text colour and the figure in white. [scale] times the design.
     */
    fun bitmap(text: String, scale: Float): Bitmap {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f * scale
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val metrics = textPaint.fontMetrics
        val padX = 10f * scale
        val padTop = 4f * scale
        val padBottom = 5f * scale
        val width = ceil(textPaint.measureText(text) + 2 * padX).toInt().coerceAtLeast(1)
        val height = ceil(metrics.descent - metrics.ascent + padTop + padBottom).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val stroke = maxOf(1f, scale.roundToInt().toFloat())
        val rect = RectF(stroke / 2, stroke / 2, width - stroke / 2, height - stroke / 2)
        val radius = height / 2f
        canvas.drawRoundRect(rect, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BACKGROUND })
        canvas.drawRoundRect(rect, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = OUTLINE
        })
        val baseline = padTop - metrics.ascent
        val split = text.indexOf('≈').let { if (it < 0) 0 else it + 1 }
        textPaint.color = SECONDARY
        canvas.drawText(text, 0, split, padX, baseline, textPaint)
        textPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawText(text, split, text.length, padX + textPaint.measureText(text, 0, split), baseline, textPaint)
        return bitmap
    }

    /**
     * Where the label goes on the surface, in GL pixels from its bottom-left corner: the bottom right
     * of the picture's area. [pictureScale] is how much the picture is enlarged on the surface.
     * Returns left, bottom, width and height.
     */
    fun placement(
        areaLeft: Int, areaBottom: Int, areaWidth: Int,
        labelWidth: Int, labelHeight: Int, labelScale: Float, pictureScale: Float,
    ): IntArray {
        val w = (labelWidth * pictureScale).roundToInt()
        val h = (labelHeight * pictureScale).roundToInt()
        val margin = (MARGIN * labelScale * pictureScale).roundToInt()
        return intArrayOf(areaLeft + areaWidth - margin - w, areaBottom + margin, w, h)
    }
}
