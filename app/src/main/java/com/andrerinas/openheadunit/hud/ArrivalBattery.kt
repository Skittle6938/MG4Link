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
import com.andrerinas.openheadunit.vehicle.ConsumptionTrip
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast
import com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider
import com.andrerinas.openheadunit.vehicle.Mg4MapsEnergyModel
import com.andrerinas.openheadunit.vehicle.StartReserve
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The battery left at the next stop: the extra map's drop (#86), on the cluster or in another app's
 * tile, the figure MG4Dash's guidance shows (the navigation broadcast's arrival_battery_percent) and
 * the preheat before a charger (#87). Maps' own figure when it sends one: its energy forecast
 * (0x8008), which the phone sends only to head units asking for a protocol version above 5.0.
 * Otherwise MG4Link works it out (#92) with its consumption model as the other apps' learning
 * corrects it (OwnLearning), never Maps' learned one (#114): the energy left less the start
 * reserve, less the road load at the trip's average speed (distance ÷ time left) and the climate
 * and electronics power for the time left, with Google's own losses as Maps applies them. Maps'
 * servers apply the same model stretch by stretch, with each one's speed and climb: on a route
 * mixing fast and slow roads, the average speed alone made this estimate higher than Maps' (225 km
 * in 3 h 19: 23 % against Maps' 16 %; 2 to 5 points too high with Waze, #114). The learning's speed
 * mix makes up for it: the air drag at the average speed, times what the trips at that average
 * speed really drove.
 */
internal object ArrivalBattery {
    /** A remaining distance older than this is not shown: the guidance stopped or the link dropped. */
    const val FRESH_MS = 30_000L

    /** The model and the reserve older than this are not used: the energy reporter stopped. */
    const val INPUTS_FRESH_MS = 90_000L

    /** The fastest average speed taken, m/s (140 km/h): a time left of a few seconds is a glitch. */
    const val MAX_SPEED = 140 / 3.6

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
    @Volatile private var remainingSeconds: Long? = null
    @Volatile private var atMs = 0L

    /**
     * What the estimate needs from the car besides its energy, read off the drawing thread: the
     * [model] with the other apps' learning's corrections and the live pace correction ([live]) in
     * it, the start reserve, the learning's speed mix per band of the average speed
     * (OwnLearning.mix, null for none) and, while the learning is applied, the same without it
     * ([raw]), for the learning to compare.
     */
    data class Inputs(
        val model: Mg4MapsEnergyModel.Model,
        val reserveWh: Int,
        val mix: List<Double>? = null,
        val raw: Inputs? = null,
        val live: Float = 1f,
    )

    @Volatile private var inputs: Inputs? = null
    @Volatile private var inputsAtMs = 0L

    /**
     * The distance and time to the next stop, from the phone's navigation position; null when
     * guidance ends.
     */
    fun onRemaining(meters: Int?, seconds: Long?, nowMs: Long = SystemClock.elapsedRealtime()) {
        remainingMeters = meters?.takeIf { it >= 0 }
        remainingSeconds = seconds?.takeIf { it >= 0 && remainingMeters != null }
        atMs = nowMs
    }

    /** The phone is still guiding and has nothing new to say (car stopped): its last figures still hold. */
    fun stillCurrent(nowMs: Long = SystemClock.elapsedRealtime()) { if (remainingMeters != null) atMs = nowMs }

    /** The remaining distance, if the phone sent one in the last [FRESH_MS]. */
    fun remaining(nowMs: Long = SystemClock.elapsedRealtime()): Int? =
        remainingMeters?.takeIf { nowMs - atMs <= FRESH_MS }

    /** The time left to the next stop, sent with [remaining]. */
    fun remainingSeconds(nowMs: Long = SystemClock.elapsedRealtime()): Long? =
        remainingSeconds?.takeIf { nowMs - atMs <= FRESH_MS }

    /** Guidance has not ended, even when its last figures are older than [FRESH_MS]. */
    fun guiding(): Boolean = remainingMeters != null

    /**
     * The model and the start reserve for the next stop, and what the other apps' learning adds
     * ([Inputs]), from the energy reporter's thread: reading them takes calls to the car, which the
     * drawing thread must not wait for.
     */
    fun onCar(model: Mg4MapsEnergyModel.Model?, reserveWh: Int, nowMs: Long = SystemClock.elapsedRealtime()) =
        onInputs(model?.let { Inputs(it, reserveWh) }, nowMs)

    fun onInputs(given: Inputs?, nowMs: Long = SystemClock.elapsedRealtime()) {
        inputs = given?.copy(reserveWh = given.reserveWh.coerceAtLeast(0),
            mix = given.mix?.takeIf { m -> m.all { it.isFinite() && it > 0 } })
        inputsAtMs = nowMs
    }

    /**
     * Battery percent at the next stop, [remainingMeters] and [remainingSeconds] away, with
     * [currentWh] of [capacityWh] left now: the energy less [reserveWh] (as sent to Maps), less the
     * road load of [model] at the average speed, its air drag times the speed [mix] of that
     * average speed's band, from the battery's side, and its climate and electronics power for the
     * time left, with Google's own losses. Null without a time left, unless already there.
     */
    fun estimate(
        currentWh: Int, capacityWh: Int, reserveWh: Int, model: Mg4MapsEnergyModel.Model,
        remainingMeters: Int, remainingSeconds: Long?, mix: List<Double>? = null,
    ): Int? {
        if (capacityWh <= 0) return null
        val left = estimateWh(currentWh, reserveWh, model, remainingMeters, remainingSeconds, mix) ?: return null
        return (left * 100.0 / capacityWh).roundToInt().coerceIn(0, 100)
    }

    /** The energy left at the next stop, Wh (start reserve taken off), as in [estimate]. */
    fun estimateWh(
        currentWh: Int, reserveWh: Int, model: Mg4MapsEnergyModel.Model,
        remainingMeters: Int, remainingSeconds: Long?, mix: List<Double>? = null,
    ): Double? {
        if (remainingMeters < 0) return null
        var left = StartReserve.sentWh(currentWh, reserveWh).toDouble()
        if (remainingMeters > 0) {
            val seconds = remainingSeconds?.takeIf { it > 0 } ?: return null
            val speed = (remainingMeters.toDouble() / seconds).coerceAtMost(MAX_SPEED)
            val k = mix?.getOrNull(ConsumptionTrip.band(speed * 3.6))?.takeIf { it.isFinite() && it > 0 } ?: 1.0
            // Google's own losses, as Maps applies them (ConsumptionTrip.GOOGLE_ROAD and GOOGLE_AUX).
            val force = (model.a + model.c * speed * speed * k) / Mg4MapsEnergyModel.DRIVETRAIN *
                ConsumptionTrip.GOOGLE_ROAD
            left -= force * remainingMeters / 3600.0 + auxWatts(model.aux, model.tempC) * ConsumptionTrip.GOOGLE_AUX * seconds / 3600.0
        }
        return left
    }

    /**
     * MG4Link's own forecast: [wh] left at the next stop (start reserve taken off), made with
     * [inputs], and [rawWh] the same without the other apps' learning.
     */
    class Own(val wh: Int, val inputs: Inputs, val rawWh: Int)

    /**
     * MG4Link's own forecast for the other apps' learning while another app guides (#114): null
     * when Maps sent a forecast lately, without guidance or the inputs.
     */
    fun own(nowMs: Long, currentWh: Int): Own? {
        if (MapsEnergyForecast.current(nowMs) != null) return null
        val meters = remaining(nowMs) ?: return null
        val given = inputs?.takeIf { nowMs - inputsAtMs <= INPUTS_FRESH_MS } ?: return null
        val seconds = remainingSeconds(nowMs)
        val wh = estimateWh(currentWh, given.reserveWh, given.model, meters, seconds, given.mix) ?: return null
        val raw = given.raw?.let { estimateWh(currentWh, it.reserveWh, it.model, meters, seconds) } ?: wh
        return Own(wh.roundToInt(), given, raw.roundToInt())
    }

    /**
     * The climate and electronics power, W, at [tempC] in the model's (outside °C, W) table, in a
     * straight line between its rows and held beyond them; 20 °C when the temperature is unknown,
     * as the model itself takes.
     */
    fun auxWatts(table: List<Pair<Float, Int>>, tempC: Float?): Double {
        if (table.isEmpty()) return 0.0
        val t = tempC ?: 20f
        if (t <= table.first().first) return table.first().second.toDouble()
        if (t >= table.last().first) return table.last().second.toDouble()
        val upper = table.indexOfFirst { it.first >= t }
        val (t0, w0) = table[upper - 1]
        val (t1, w1) = table[upper]
        return w0 + (w1 - w0) * ((t - t0) / (t1 - t0)).toDouble()
    }

    /**
     * The battery percent at the next stop now, or null without guidance, a reading of the car or
     * the model. The figure the drop, MG4Dash's guidance and the preheat all use: Maps' own when it
     * sent a forecast lately, MG4Link's estimate otherwise.
     */
    fun percent(
        nowMs: Long = SystemClock.elapsedRealtime(),
        car: Mg4EnergyProvider.EnergySnapshot? = Mg4EnergyProvider.snapshot(),
    ): Int? {
        val meters = remaining(nowMs) ?: return null
        val energy = car ?: return null
        mapsPercent(nowMs, energy.capacityWh)?.let { return it }
        val given = inputs?.takeIf { nowMs - inputsAtMs <= INPUTS_FRESH_MS } ?: return null
        return estimate(energy.currentWh, energy.capacityWh, given.reserveWh, given.model, meters, remainingSeconds(nowMs), given.mix)
    }

    /**
     * Maps' battery at the next stop, from its forecast of the last [MapsEnergyForecast.FRESH_MS]:
     * its energy in the Wh MG4Link sends, over [capacityWh], the capacity sent. Null without one.
     */
    fun mapsPercent(nowMs: Long, capacityWh: Int): Int? {
        val next = MapsEnergyForecast.current(nowMs)?.nextStop ?: return null
        return MapsEnergyForecast.percent(next.energyWh, capacityWh)
    }

    /** What the label shows: the figure ("42", drawn with a bolt under it) and the percent its level and colour come from. */
    data class Label(val text: String, val percent: Int)

    /** The label now, or null when the option is off or there is nothing to show. */
    fun label(context: Context): Label? {
        val settings = com.andrerinas.openheadunit.App.provide(context).settings
        if (!settings.extraMap || !settings.clusterArrivalBattery) return null
        val value = percent() ?: return null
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
