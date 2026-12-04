package com.andrerinas.openheadunit.connection

import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Stops switching a USB device into Android Auto mode when it keeps falling back out of it (#91).
 * A wireless adapter left on the car's socket ("Android smartBox") left Android Auto mode within a
 * second of each switch, MG4Link switched it again every few seconds, and while that went on the
 * connection counted as busy: wireless Android Auto never started. After [MAX_SWITCHES] switches
 * in a row without an Android Auto session over USB, the device is left alone for [PAUSE_MS], or
 * until the driver asks to connect ([reset]).
 */
object UsbBounceGuard {
    /** Switches in a row: a phone stays in Android Auto mode at the first, or the second when it asks for permission. */
    const val MAX_SWITCHES = 3

    /** How long a device that kept falling back is left alone. */
    const val PAUSE_MS = 5 * 60_000L

    /** Switches further apart than this are not in a row: the count starts again. */
    const val ROW_GAP_MS = 60_000L

    /** Requests this close are one switch: the attach and the service's own check ask together. */
    const val SAME_SWITCH_MS = 1_000L

    enum class Decision { SWITCH, PAUSE_STARTS, PAUSED }

    private class Row(var count: Int = 0, var lastMs: Long? = null, var pausedUntilMs: Long? = null)

    private val rows = HashMap<String, Row>()

    /** Whether the device named [key] may be switched now; a switch it allows is counted. */
    @Synchronized
    fun decide(key: String, nowMs: Long): Decision {
        val row = rows.getOrPut(key) { Row() }
        row.pausedUntilMs?.let { until ->
            if (nowMs < until) return Decision.PAUSED
            row.pausedUntilMs = null
            row.count = 0
        }
        val last = row.lastMs
        if (last != null && nowMs - last <= SAME_SWITCH_MS) return Decision.SWITCH
        if (last == null || nowMs - last > ROW_GAP_MS) row.count = 0
        if (row.count >= MAX_SWITCHES) {
            row.pausedUntilMs = nowMs + PAUSE_MS
            row.lastMs = null
            return Decision.PAUSE_STARTS
        }
        row.count++
        row.lastMs = nowMs
        return Decision.SWITCH
    }

    /** Whether the device named [key] is being left alone. */
    @Synchronized
    fun isPaused(key: String, nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        rows[key]?.pausedUntilMs?.let { nowMs < it } == true

    /** [decide], with a log line when the device is left alone; true when it may be switched. */
    fun allow(key: String, nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        when (decide(key, nowMs)) {
            Decision.SWITCH -> true
            Decision.PAUSE_STARTS -> {
                AppLog.w("USB: $key left Android Auto mode $MAX_SWITCHES times in a row - left alone for " +
                    "${PAUSE_MS / 60_000} min, or until Connect is touched (a wireless adapter on the socket?)")
                false
            }
            Decision.PAUSED -> {
                AppLog.i("USB: $key is being left alone after falling back out of Android Auto mode")
                false
            }
        }

    /** Android Auto started over USB: every device starts afresh. */
    @Synchronized
    fun onUsbSessionStarted() = rows.clear()

    /** The driver asked to connect: every device gets its chance again. */
    @Synchronized
    fun reset() = rows.clear()
}
