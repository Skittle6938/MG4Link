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

    const val GREEN = 0xFF34A853.toInt()
    const val AMBER = 0xFFF29900.toInt()
    const val RED = 0xFFEA4335.toInt()

    /** The battery's empty part and terminal: a see-through grey, as on a phone's battery gauge. */
    const val EMPTY = 0xB35F6680.toInt()

    /** Google Maps' destination pin and its hole. */
    const val PIN = 0xFFEA4335.toInt()
    const val PIN_HOLE = 0xFFB31412.toInt()

    /** The short caption over the battery: Battery At Arrival. */
    const val CAPTION = "BAA"

    /** How much larger than the design the label is drawn, for the density the map is declared at. */
    fun scale(density: Int): Float = density / DESIGN_DENSITY

    /**
     * The label as a battery in the style of a phone's battery gauge (approved 2026-12-02): no
     * outline, a fixed width whatever the figure, a grey body that empties from the right, the part
     * still charged in the colour of [percent] (see [levelColor]), the figure alone in white digits
     * across it, and a short caption above ([CAPTION]). Narrow enough for the corner right of Maps'
     * centred arrival bar on the cluster. [scale] times the design.
     */
    /** What says "at arrival" over the battery: the BAA caption or a destination pin. */
    enum class Marker { CAPTION, PIN }

    fun bitmap(text: String, scale: Float, percent: Int, marker: Marker = Marker.CAPTION): Bitmap {
        val digitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 16f * scale
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            color = 0xFFFFFFFF.toInt()
            setShadowLayer(1.5f * scale, 0f, 0f, SHADOW)
        }
        val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 8.5f * scale
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.12f
            color = INK
            setShadowLayer(1.5f * scale, 0f, 0f, SHADOW)
        }
        val digits = android.graphics.Rect().also { digitPaint.getTextBounds("0123456789", 0, 10, it) }
        val caption = android.graphics.Rect().also { captionPaint.getTextBounds(CAPTION, 0, CAPTION.length, it) }
        // A pin is taller than the caption: the room over the battery follows the marker.
        val markerHeight = if (marker == Marker.PIN) 11f * scale else caption.height().toFloat()
        val room = 3f * scale // for the shadows
        val bodyWidth = 34f * scale
        val bodyHeight = 20f * scale
        val tipWidth = 2.5f * scale
        val tipHeight = bodyHeight * 0.45f
        val gap = maxOf(1f, 1f * scale)
        val captionGap = 2f * scale
        val width = ceil(room + bodyWidth + gap + tipWidth + room).toInt()
        val height = ceil(room + markerHeight + captionGap + bodyHeight + room).toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bodyTop = room + markerHeight + captionGap
        val body = RectF(room, bodyTop, room + bodyWidth, bodyTop + bodyHeight)
        val corner = 4.5f * scale
        // The empty body and terminal, then the charge clipped to the body's rounded shape.
        val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = EMPTY }
        canvas.drawRoundRect(body, corner, corner, empty)
        val tipTop = bodyTop + (bodyHeight - tipHeight) / 2
        canvas.drawRoundRect(RectF(body.right + gap, tipTop, body.right + gap + tipWidth, tipTop + tipHeight),
            1.2f * scale, 1.2f * scale, empty)
        val charged = percent.coerceIn(0, 100) / 100f
        if (charged > 0f) {
            canvas.save()
            canvas.clipPath(android.graphics.Path().apply { addRoundRect(body, corner, corner, android.graphics.Path.Direction.CW) })
            canvas.drawRect(body.left, body.top, body.left + bodyWidth * charged, body.bottom,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = levelColor(percent) })
            canvas.restore()
        }
        val textWidth = digitPaint.measureText(text)
        canvas.drawText(text, body.centerX() - textWidth / 2,
            body.centerY() + digits.height() / 2f - digits.bottom, digitPaint)
        if (marker == Marker.PIN) {
            drawPin(canvas, body.centerX(), room, markerHeight, scale)
        } else {
            val captionWidth = captionPaint.measureText(CAPTION)
            canvas.drawText(CAPTION, body.centerX() - captionWidth / 2, room - caption.top, captionPaint)
        }
        return bitmap
    }

    /** Google Maps' destination pin, [height] tall from [top]: a red drop with a dark hole. */
    private fun drawPin(canvas: Canvas, centreX: Float, top: Float, height: Float, scale: Float) {
        val radius = height * 0.36f
        val cy = top + radius
        val tipY = top + height
        val path = android.graphics.Path().apply {
            // The circle's upper part, then two tangents meeting at the tip.
            val angle = Math.toDegrees(Math.asin((radius / (tipY - cy)).toDouble())).toFloat()
            arcTo(RectF(centreX - radius, cy - radius, centreX + radius, cy + radius), 90f + angle, 360f - 2 * angle)
            lineTo(centreX, tipY)
            close()
        }
        canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PIN
            setShadowLayer(1.5f * scale, 0f, 0f, SHADOW)
        })
        canvas.drawCircle(centreX, cy, radius * 0.42f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PIN_HOLE })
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
