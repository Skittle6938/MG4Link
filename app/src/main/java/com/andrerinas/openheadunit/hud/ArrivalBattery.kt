package com.andrerinas.openheadunit.hud

import android.os.SystemClock
import kotlin.math.roundToInt

/**
 * The battery left at the next stop, as MG4Link estimates it for the cluster map (#86). Maps does not
 * send its own figure to the car (checked 2026-12-01: its navigation messages carry distance and time
 * only), so this is the car's battery less the share of the car's range the remaining distance uses.
 */
internal object ArrivalBattery {
    /** A remaining distance older than this is not shown: the guidance stopped or the link dropped. */
    const val FRESH_MS = 30_000L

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

    /** Where the label sits, from the display's right and bottom edges: bottom right of the map. */
    fun offsets(displayWidth: Int, displayHeight: Int, mapX: Int, mapY: Int, side: Int): IntArray {
        val scale = side / 260f
        val right = displayWidth - (mapX + side) + Math.round(MARGIN * scale)
        val bottom = displayHeight - (mapY + side) + Math.round(ABOVE_ETA * scale)
        return intArrayOf(right.coerceAtLeast(0), bottom.coerceAtLeast(0))
    }

    /** Margin from the map's right edge, in the 260 px design's pixels. */
    private const val MARGIN = 6f

    /** Room left under the label for Maps' arrival-time bar, shown at the smaller sizes. */
    private const val ABOVE_ETA = 38f
}
