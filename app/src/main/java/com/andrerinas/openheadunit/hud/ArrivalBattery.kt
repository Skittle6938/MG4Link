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

    /** Google's light text on dark maps, for the battery's outline and the figure, and its soft shadow. */
    const val INK = 0xFFE8EAED.toInt()
    const val SECONDARY = 0xFFBDC1C6.toInt()
    const val SHADOW = 0xB3000000.toInt()

    /** Margin from the picture's right and bottom edges, at the design density. */
    const val MARGIN = 6f

    /** From the picture's right edge: the bitmap's own shadow room makes up the rest. */
    const val MARGIN_RIGHT = 3f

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

    /** What the label shows: its text ("≈ 42 %") and the percent its colour comes from. */
    data class Label(val text: String, val percent: Int)

    /** The label now, or null when the option is off or there is nothing to show. */
    fun label(context: Context): Label? {
        val settings = com.andrerinas.openheadunit.App.provide(context).settings
        if (!settings.extraMap || !settings.clusterArrivalBattery) return null
        val meters = remaining() ?: return null
        val car = com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.snapshot()?.takeIf { !it.demo } ?: return null
        val value = estimate(car.batteryPercent, car.rangeKm, meters) ?: return null
        return Label(value.toString(), value)
    }

    /** Google's green from 30 %, amber from 15 %, red below: the battery's fill. */
    fun levelColor(percent: Int): Int = when {
        percent >= 30 -> GREEN
        percent >= 15 -> AMBER
        else -> RED
    }

    const val GREEN = 0xFF1E8E3E.toInt()
    const val AMBER = 0xFFE37400.toInt()
    const val RED = 0xFFD93025.toInt()

    /** How much larger than the design the label is drawn, for the density the map is declared at. */
    fun scale(density: Int): Float = density / DESIGN_DENSITY

    /**
     * The label as a small horizontal battery in Google's style: a rounded outline and its terminal
     * in Maps' light text colour, filled with the colour of [percent] (see [levelColor]), the figure
     * alone inside in large white digits: the battery says it is a percentage, and without "≈" or
     * "%" it stays narrow enough for the corner right of Maps' arrival bar (approved 2026-12-02).
     * Nothing around the battery. [scale] times the design.
     */
    fun bitmap(text: String, scale: Float, percent: Int): Bitmap {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // Three digits (a full battery on a short trip) a little smaller, to stay as narrow.
            textSize = (if (text.length >= 3) 15f else 19f) * scale
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val bounds = android.graphics.Rect()
        textPaint.getTextBounds("0123456789", 0, 10, bounds)
        val stroke = maxOf(1f, 1.5f * scale)
        val padX = 3.5f * scale
        val padY = 2.5f * scale
        val room = 3f * scale // for the shadow
        val bodyWidth = textPaint.measureText(text) + 2 * padX + 2 * stroke
        val bodyHeight = bounds.height() + 2 * padY + 2 * stroke
        val tipWidth = 2.5f * scale
        val tipHeight = bodyHeight * 0.42f
        val gap = maxOf(1f, 0.8f * scale)
        val width = ceil(room + bodyWidth + gap + tipWidth + room).toInt()
        val height = ceil(room + bodyHeight + room).toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = INK
            setShadowLayer(2f * scale, 0f, 0f, SHADOW)
        }
        val body = RectF(room + stroke / 2, room + stroke / 2, room + bodyWidth - stroke / 2, room + bodyHeight - stroke / 2)
        val corner = 3.5f * scale
        canvas.drawRoundRect(body, corner, corner, line)
        val inside = RectF(body.left + stroke / 2, body.top + stroke / 2, body.right - stroke / 2, body.bottom - stroke / 2)
        canvas.drawRoundRect(inside, maxOf(0f, corner - stroke / 2), maxOf(0f, corner - stroke / 2),
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = levelColor(percent) })
        val tipTop = room + (bodyHeight - tipHeight) / 2
        val tip = RectF(room + bodyWidth + gap, tipTop, room + bodyWidth + gap + tipWidth, tipTop + tipHeight)
        canvas.drawRoundRect(tip, 1.2f * scale, 1.2f * scale, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            setShadowLayer(2f * scale, 0f, 0f, SHADOW)
        })
        val left = room + stroke + padX
        val baseline = room + (bodyHeight + bounds.height()) / 2f - bounds.bottom
        textPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawText(text, left, baseline, textPaint)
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
        val right = (MARGIN_RIGHT * labelScale * pictureScale).roundToInt()
        return intArrayOf(areaLeft + areaWidth - right - w, areaBottom + margin, w, h)
    }
}
