package com.andrerinas.openheadunit.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.ClusterVideo
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The advanced guidance for the instrument cluster, in the layout of MG4 Dash's guidance widget:
 * the next manoeuvre, then Maps' next charge in full (or its next stop), a line for the stops left
 * out, and the destination. Text only, on a transparent background: the cluster is almost black
 * behind it. Drawn in cluster pixels, scaled from the 260 px design.
 */
internal object ClusterGuidanceCard {
    /** What the card shows; built from the guidance MG4Link already reads (AapNavigation). */
    data class State(
        val maneuver: Int?,
        val exitNumber: Int?,
        val exitAngle: Int?,
        val clockwise: Boolean,
        val distanceMeters: Int?,
        val action: String,
        val road: String,
        /** Maps' stops, from its battery forecast; null without a fresh one. */
        val stops: List<RouteStops.Stop>?,
        /** Without stops: the next stop as the guidance gives it. */
        val nextStopMeters: Int?,
        val nextStopSeconds: Long?,
        val nextStopPercent: Int?,
    )

    /** One stop's row: its kind, title, figures line and the battery on the right. */
    data class Row(
        val kind: Kind,
        val title: String,
        val figures: String,
        val arrivalPercent: Int?,
        val departurePercent: Int?,
        val chargeSeconds: Int?,
    )

    enum class Kind { CHARGE, STOP, DESTINATION }

    /** The rows under the manoeuvre and the number of stops left out between them. Pure. */
    fun rows(state: State, now: Long, clock: (Long) -> String, destinationLabel: String): Pair<List<Row>, Int> {
        val stops = state.stops
        if (stops.isNullOrEmpty()) {
            val meters = state.nextStopMeters ?: return emptyList<Row>() to 0
            val seconds = state.nextStopSeconds
            val figures = listOfNotNull(seconds?.let { duration(it) }, distance(meters),
                seconds?.let { clock(now + it * 1000) }).joinToString(" · ")
            return listOf(Row(Kind.DESTINATION, destinationLabel, figures, state.nextStopPercent, null, null)) to 0
        }
        // Arrival time at each stop: the legs and the charges before it.
        // A missing duration makes later clock times unknown. Keep the leg figures and battery.
        val arrivals = arrayOfNulls<Long>(stops.size)
        var seconds = 0L
        for ((i, stop) in stops.withIndex()) {
            seconds += stop.legSeconds ?: break
            arrivals[i] = seconds
            if (stop.charge != null) seconds += stop.charge.chargeSeconds ?: break
        }
        fun row(i: Int): Row {
            val s = stops[i]
            val figures = listOfNotNull(s.legSeconds?.let { duration(it.toLong()) }, s.legMeters?.let { distance(it) },
                arrivals[i]?.let { clock(now + it * 1000) }).joinToString(" · ")
            val kind = when { s.destination -> Kind.DESTINATION; s.charge != null -> Kind.CHARGE; else -> Kind.STOP }
            val title = if (s.destination) destinationLabel else s.name ?: destinationLabel
            return Row(kind, title, figures, s.arrivalPercent, s.charge?.departurePercent, s.charge?.chargeSeconds)
        }
        val last = stops.lastIndex
        val shown = stops.indexOfFirst { !it.destination && it.charge != null }.takeIf { it >= 0 }
            ?: (0 until last).firstOrNull()
        val rows = listOfNotNull(shown?.let { row(it) }, row(last))
        return rows to (stops.size - rows.size)
    }

    fun duration(seconds: Long): String {
        val minutes = ((seconds + 30) / 60).coerceAtLeast(1)
        return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${"%02d".format(minutes % 60)}"
    }

    fun distance(meters: Int): String = when {
        meters < 1000 -> "${(meters / 10.0).roundToInt() * 10} m"
        meters < 10_000 -> String.format(Locale.getDefault(), "%.1f km", meters / 1000.0)
        else -> "${(meters / 1000.0).roundToInt()} km"
    }

    /** The distance to the manoeuvre, rounded like the car's own guidance. */
    fun maneuverDistance(meters: Int): String = when {
        meters < 300 -> "${(meters / 10.0).roundToInt() * 10} m"
        meters < 1000 -> "${(meters / 50.0).roundToInt() * 50} m"
        else -> distance(meters)
    }

    fun render(context: Context, state: State, side: Int, now: Long = System.currentTimeMillis()): Bitmap {
        val k = side / 260f
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        backdrop(bitmap, runCatching { com.andrerinas.openheadunit.App.provide(context).settings.clusterEdgeFade }.getOrDefault(true))
        val c = Canvas(bitmap)
        c.scale(k, k)
        val timeFormat = android.text.format.DateFormat.getTimeFormat(context)
        val (rows, hidden) = rows(state, now, { timeFormat.format(Date(it)) }, context.getString(R.string.cluster_guidance_destination))

        // No stop but the destination, or none at all: the same, larger, to use the room left.
        if (rows.size <= 1) {
            if (rows.isEmpty()) c.translate(0f, 66f)
            c.save(); c.translate(40f, 64f); c.scale(1.35f, 1.35f); drawManeuver(c, state, 0f, 0f); c.restore()
            text(c, state.distanceMeters?.let { maneuverDistance(it) } ?: "", 84f, 62f, 46f, INK, bold = true, maxWidth = 168f)
            text(c, state.action, 84f, 92f, 19f, INK, bold = true, maxWidth = 168f)
            text(c, state.road, 84f, 115f, 16f, SUB, bold = false, maxWidth = 168f)
            val row = rows.firstOrNull() ?: return bitmap
            c.drawRect(8f, 136f, 252f, 137f, Paint().apply { color = DIVIDER })
            c.save(); c.translate(19f, 172f); c.scale(1.35f, 1.35f); drawKind(c, row.kind, 0f, 0f); c.restore()
            val percentWidth = if (row.arrivalPercent != null) 70f else 0f
            text(c, row.title, 42f, 178f, 21f, INK, bold = true, maxWidth = 210f - percentWidth)
            row.arrivalPercent?.let { p -> text(c, "$p %", 252f, 180f, 28f, levelColor(p), bold = true, maxWidth = 70f, alignRight = true) }
            text(c, row.figures, 42f, 208f, 17f, SUB, bold = false, maxWidth = 210f)
            return bitmap
        }
        drawManeuver(c, state, 34f, 48f)
        text(c, state.distanceMeters?.let { maneuverDistance(it) } ?: "", 66f, 46f, 34f, INK, bold = true, maxWidth = 186f)
        text(c, state.action, 66f, 68f, 15f, INK, bold = true, maxWidth = 186f)
        text(c, state.road, 66f, 86f, 13f, SUB, bold = false, maxWidth = 186f)
        c.drawRect(8f, 96f, 252f, 97f, Paint().apply { color = DIVIDER })

        var y = 106f
        rows.forEachIndexed { i, row ->
            if (i == rows.lastIndex && hidden > 0) {
                val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SUB }
                for (d in 0..2) c.drawCircle(12f + d * 5f, y + 7f, 1.3f, dots)
                text(c, context.resources.getQuantityString(R.plurals.cluster_guidance_more_stops, hidden, hidden),
                    30f, y + 12f, 12f, SUB, bold = false, maxWidth = 222f)
                y += 22f
            }
            drawKind(c, row.kind, 16f, y + 12f)
            val percentWidth = if (row.kind == Kind.DESTINATION && row.arrivalPercent != null) 52f else 0f
            text(c, row.title, 30f, y + 14f, 15f, INK, bold = true, maxWidth = 222f - percentWidth)
            text(c, row.figures, 30f, y + 32f, 12f, SUB, bold = false, maxWidth = 222f - percentWidth)
            if (row.kind == Kind.DESTINATION || row.kind == Kind.STOP && row.departurePercent == null) {
                row.arrivalPercent?.let { p ->
                    text(c, "$p %", 252f, y + 16f, 17f, levelColor(p), bold = true, maxWidth = 52f, alignRight = true)
                }
                y += 48f
            } else {
                var x = 30f
                row.arrivalPercent?.let { p -> x += text(c, "$p %", x, y + 52f, 15f, levelColor(p), bold = true, maxWidth = 60f) }
                row.departurePercent?.let { p -> x += text(c, " → $p %", x, y + 52f, 15f, INK, bold = true, maxWidth = 80f) }
                row.chargeSeconds?.let {
                    text(c, context.getString(R.string.cluster_guidance_charge, duration(it.toLong())),
                        x + 8f, y + 52f, 12f, SUB, bold = false, maxWidth = 252f - x - 8f)
                }
                y += 64f
            }
        }
        return bitmap
    }

    private fun levelColor(percent: Int): Int = when {
        percent <= 10 -> ArrivalBattery.RED
        percent <= 20 -> ArrivalBattery.AMBER
        else -> INK
    }

    /** Draws [s] with its left (or right) edge at [x], baseline [y]; returns the width drawn. */
    private fun text(
        c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean,
        maxWidth: Float, alignRight: Boolean = false,
    ): Float {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val shown = TextUtils.ellipsize(s, paint, maxWidth, TextUtils.TruncateAt.END).toString()
        val width = paint.measureText(shown)
        c.drawText(shown, if (alignRight) x - width else x, y, paint)
        return width
    }

    private fun stroke(width: Float = 5f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK; style = Paint.Style.STROKE; strokeWidth = width; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    private fun fill(color: Int = INK) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    /** An arrowhead at ([x], [y]) pointing along [bearing], degrees clockwise from up. */
    private fun head(c: Canvas, x: Float, y: Float, bearing: Double, size: Float = 9f) {
        val a = Math.toRadians(bearing)
        fun at(r: Float, da: Double) = (x + r * sin(a + da)).toFloat() to (y - r * cos(a + da)).toFloat()
        val tip = at(size, 0.0)
        val left = at(size * 0.9f, Math.toRadians(140.0))
        val right = at(size * 0.9f, Math.toRadians(-140.0))
        c.drawPath(Path().apply { moveTo(tip.first, tip.second); lineTo(left.first, left.second); lineTo(right.first, right.second); close() }, fill())
    }

    /** The bearing of a turn, degrees clockwise from straight ahead; null for no turn. */
    fun bearing(maneuver: Int?): Double? = when (maneuver) {
        3, 5, 13, 21, 25, 27 -> -45.0
        4, 6, 14, 22, 26, 28 -> 45.0
        7, 15, 23 -> -90.0
        8, 16, 24 -> 90.0
        9, 17 -> -135.0
        10, 18 -> 135.0
        else -> null
    }

    /**
     * Where a roundabout's exit leaves, degrees clockwise from straight ahead, entering from below:
     * the angle travelled from the entry in the direction of traffic (see NavigationUpdateIntent's
     * turn_angle), mirrored for a clockwise roundabout.
     */
    fun exitBearing(angle: Int, clockwise: Boolean): Double =
        if (clockwise) (angle - 180).toDouble() else (180 - angle).toDouble()

    private fun drawManeuver(c: Canvas, s: State, cx: Float, cy: Float) {
        val line = stroke()
        when (s.maneuver) {
            11, 12, 19, 20 -> {
                // U-turn: up, over, back down on the side it turns to.
                val dir = if (s.maneuver == 11 || s.maneuver == 19) -1f else 1f
                val x2 = cx + dir * 16f
                c.drawPath(Path().apply {
                    moveTo(cx, cy + 30f); lineTo(cx, cy - 8f)
                    arcTo(RectF(minOf(cx, x2), cy - 16f, maxOf(cx, x2), cy), 180f, dir * 180f, false)
                    lineTo(x2, cy + 6f)
                }, line)
                head(c, x2, cy + 12f, 180.0)
            }
            in 30..35 -> {
                val r = 13f
                c.drawCircle(cx, cy, r, line)
                c.drawLine(cx, cy + r, cx, cy + r + 16f, line)
                val b = s.exitAngle?.let { exitBearing(it, s.clockwise) } ?: 0.0
                val a = Math.toRadians(b)
                val sx = (cx + r * sin(a)).toFloat(); val sy = (cy - r * cos(a)).toFloat()
                val ex = (cx + (r + 6f) * sin(a)).toFloat(); val ey = (cy - (r + 6f) * cos(a)).toFloat()
                c.drawLine(sx, sy, ex, ey, line)
                head(c, (cx + (r + 12f) * sin(a)).toFloat(), (cy - (r + 12f) * cos(a)).toFloat(), b)
                s.exitNumber?.takeIf { it > 0 }?.let { n ->
                    val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = INK; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
                    }
                    c.drawText(n.toString(), cx, cy + 5.5f, p)
                }
            }
            in 39..42 -> {
                // Destination: a pin.
                val p = Path().apply {
                    moveTo(cx, cy + 26f)
                    cubicTo(cx - 20f, cy, cx - 18f, cy - 24f, cx, cy - 24f)
                    cubicTo(cx + 18f, cy - 24f, cx + 20f, cy, cx, cy + 26f)
                    close()
                }
                c.drawPath(p, fill())
                c.drawCircle(cx, cy - 8f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0; xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR) })
            }
            else -> {
                val b = bearing(s.maneuver)
                if (b == null) {
                    c.drawLine(cx, cy + 30f, cx, cy - 18f, line)
                    head(c, cx, cy - 26f, 0.0)
                } else {
                    val a = Math.toRadians(b)
                    val len = 15f
                    val ex = (cx + len * sin(a)).toFloat(); val ey = (cy - 4f - len * cos(a)).toFloat()
                    c.drawPath(Path().apply { moveTo(cx, cy + 30f); lineTo(cx, cy - 4f); lineTo(ex, ey) }, line)
                    head(c, (cx + (len + 7f) * sin(a)).toFloat(), (cy - 4f - (len + 7f) * cos(a)).toFloat(), b)
                }
            }
        }
    }

    private fun drawKind(c: Canvas, kind: Kind, cx: Float, cy: Float) {
        when (kind) {
            Kind.CHARGE -> c.drawPath(Path().apply {
                moveTo(cx + 3f, cy - 12f); lineTo(cx - 6f, cy + 2f); lineTo(cx - 1f, cy + 2f)
                lineTo(cx - 4f, cy + 13f); lineTo(cx + 6f, cy - 3f); lineTo(cx + 1f, cy - 3f); lineTo(cx + 5f, cy - 12f); close()
            }, fill(ACCENT))
            Kind.STOP -> {
                c.drawCircle(cx, cy - 2f, 6f, fill())
                c.drawCircle(cx, cy - 2f, 2.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
                })
            }
            Kind.DESTINATION -> c.drawPath(Path().apply {
                moveTo(cx - 7f, cy - 9f); lineTo(cx - 2f, cy - 11f); lineTo(cx + 3f, cy - 9f); lineTo(cx + 8f, cy - 11f)
                lineTo(cx + 8f, cy + 10f); lineTo(cx + 3f, cy + 12f); lineTo(cx - 2f, cy + 10f); lineTo(cx - 7f, cy + 12f); close()
            }, fill())
        }
    }

    @Volatile private var cachedBackdropKey: Long = -1L
    @Volatile private var cachedBackdropPixels: IntArray? = null

    /**
     * Black under the card, so the car's own guidance text and arrow do not show through (#108),
     * with the extra map's rounded corners and edge fade to transparent (#86), or a sharp edge
     * without [fade] (#108).
     */
    internal fun backdrop(bitmap: Bitmap, fade: Boolean = true) {
        val side = bitmap.width
        val key = (side.toLong() shl 1) or (if (fade) 1L else 0L)
        var pixels = if (cachedBackdropKey == key) cachedBackdropPixels else null
        if (pixels == null || pixels.size != side * side) {
            val k = side / 260f
            val radius = ClusterVideo.CLUSTER_CORNER * k
            val width = ClusterVideo.CLUSTER_FADE * k
            val half = side / 2f
            pixels = IntArray(side * side)
            for (y in 0 until side) for (x in 0 until side) {
                // Signed distance to the rounded square's edge, negative inside.
                val qx = abs(x + 0.5f - half) - (half - radius)
                val qy = abs(y + 0.5f - half) - (half - radius)
                val dist = hypot(max(qx, 0f), max(qy, 0f)) + min(max(qx, qy), 0f) - radius
                // Faded over its width, or a one-pixel soft edge as the map's corners.
                val linear = (if (fade) -dist / width else 0.5f - dist).coerceIn(0f, 1f)
                val alpha = if (fade) linear * linear * (3f - 2f * linear) else linear
                pixels[y * side + x] = (alpha * 255f).roundToInt() shl 24
            }
            cachedBackdropPixels = pixels
            cachedBackdropKey = key
        }
        bitmap.setPixels(pixels, 0, side, 0, 0, side, side)
    }

    /** The approved colours: the extra map's ink, MG4 Dash's default accent for a charge. */
    const val INK = 0xFFE8EAED.toInt()
    const val SUB = 0xFFB0B6BE.toInt()
    const val DIVIDER = 0x5AE8EAED
    const val ACCENT = 0xFF00D2FF.toInt()
}
