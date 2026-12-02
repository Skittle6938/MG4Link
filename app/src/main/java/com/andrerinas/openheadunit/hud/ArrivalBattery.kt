package com.andrerinas.openheadunit.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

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

    /** Google's light text on dark maps, for the drop's outline, and the soft shadow under it and the figure. */
    const val INK = 0xFFE8EAED.toInt()
    const val SHADOW = 0xB3000000.toInt()

    /** The drop's dark body, over which it fills up. */
    const val BODY = 0xF0141416.toInt()

    /** The drop's head radius at the design density: 36 px wide, the corner right of Maps' arrival bar. */
    const val HEAD = 18f

    /** The figure's size in the head at the design density; three digits ("100") are a fifth smaller. */
    const val DIGITS = 22f

    /** How far above the head's centre the figure sits, to leave the bolt room, at the design density. */
    const val FIGURE_RAISE = 3f

    /** How much larger than its outline the bolt is drawn (approved 2026-12-02, mock-up E2). */
    const val BOLT_SIZE = 1.7f

    /** How far below the head's centre the bolt's centre sits, at the design density. */
    const val BOLT_DROP = 16f

    /** Room left round the drop in its bitmap for the outline and the shadow, at the design density. */
    const val ROOM = 5f

    /** From the picture's bottom edge to the bitmap's: with [ROOM], the tip ends 7 px above it. */
    const val MARGIN = 2f

    /** From the picture's right edge to the bitmap's: with [ROOM], the drop ends 8 px inside it. */
    const val MARGIN_RIGHT = 3f

    /** Points along the level's wavy surface. */
    private const val WAVE_STEPS = 40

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

    /** What the label shows: the figure ("42", drawn with a bolt under it) and the percent its level and colour come from. */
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

    /** Google's green from 30 %, amber from 15 %, red below: the drop's level. */
    fun levelColor(percent: Int): Int = when {
        percent >= 30 -> GREEN
        percent >= 15 -> AMBER
        else -> RED
    }

    const val GREEN = 0xFF34A853.toInt()
    const val AMBER = 0xFFF29900.toInt()
    const val RED = 0xFFEA4335.toInt()

    /** How much larger than the design the label is drawn, for the density the map is declared at. */
    fun scale(density: Int): Float = density / DESIGN_DENSITY

    /**
     * The label as a map drop that fills up like a liquid (approved 2026-12-02): Material's
     * location_on shape, a dark body with a light outline, filled from its tip up to [percent] in
     * the level's colour (see [levelColor]) with a small wave on the surface, and the figure in large
     * white digits in its head, a white bolt under it down in the drop's point.
     * One size whatever the figure, narrow enough for the corner right of Maps' centred arrival bar
     * on the cluster. [scale] times the design.
     */
    fun bitmap(text: String, scale: Float, percent: Int): Bitmap {
        val radius = HEAD * scale
        val below = radius * 13f / 7f // from the head's centre down to the tip
        val room = ROOM * scale
        val width = ceil(room + 2 * radius + room).toInt()
        val height = ceil(room + radius + below + room).toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // Anchored to the bitmap's bottom right, as the bitmap is to the picture's (see placement).
        val cx = width - room - radius
        val tip = height - room
        val cy = tip - below
        val drop = Path().apply {
            // The head's upper half, then sides curving in to the tip.
            moveTo(cx - radius, cy)
            arcTo(RectF(cx - radius, cy - radius, cx + radius, cy + radius), 180f, 180f, false)
            cubicTo(cx + radius, cy + radius * 0.75f, cx, tip, cx, tip)
            cubicTo(cx, tip, cx - radius, cy + radius * 0.75f, cx - radius, cy)
            close()
        }
        canvas.drawPath(drop, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BODY
            setShadowLayer(2.5f * scale, 0f, 0f, SHADOW)
        })
        // The level from the tip up, a little of it always showing, its surface one and a half waves.
        val top = cy - radius
        val surface = tip - (tip - top) * maxOf(0.08f, percent.coerceIn(0, 100) / 100f)
        val amplitude = 1.5f * scale
        val liquid = Path().apply {
            moveTo(cx - radius - room, tip + room)
            for (i in 0..WAVE_STEPS) {
                val x = cx - radius + 2 * radius * i / WAVE_STEPS
                lineTo(x, surface + amplitude * sin(i * 3 * PI / WAVE_STEPS).toFloat())
            }
            lineTo(cx + radius + room, tip + room)
            close()
        }
        canvas.save()
        canvas.clipPath(drop)
        canvas.drawPath(liquid, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = levelColor(percent) })
        canvas.restore()
        canvas.drawPath(drop, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * scale
            color = INK
        })
        // The figure a little above the head's centre, three digits a fifth smaller.
        val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (if (text.length >= 3) DIGITS * 0.8f else DIGITS) * scale
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            color = 0xFFFFFFFF.toInt()
            setShadowLayer(1.5f * scale, 0f, 0f, SHADOW)
        }
        val bounds = Rect().also { digits.getTextBounds(text, 0, text.length, it) }
        canvas.drawText(text, cx - bounds.exactCenterX(), cy - FIGURE_RAISE * scale - bounds.exactCenterY(), digits)
        // A bolt under it, down in the drop's point: it is the battery's charge.
        val boltY = cy + BOLT_DROP * scale
        val bolt = Path().apply {
            BOLT.forEachIndexed { i, (x, y) ->
                val px = cx + x * BOLT_SIZE * scale
                val py = boltY + y * BOLT_SIZE * scale
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            close()
        }
        canvas.drawPath(bolt, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            setShadowLayer(1.5f * scale, 0f, 0f, SHADOW)
        })
        return bitmap
    }

    /** A bolt, 6.4 x 10 around its centre at the design density before [BOLT_SIZE]. */
    private val BOLT = listOf(1.8f to -5f, -3.2f to 0.9f, -0.2f to 0.9f, -1.8f to 5f, 3.2f to -0.9f, 0.2f to -0.9f)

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
