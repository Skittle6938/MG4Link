package com.andrerinas.openheadunit.aap

import android.os.Handler
import android.os.Looper

/**
 * Sends the guidance again when the battery at arrival changes between two navigation messages of
 * the phone: a new reading of the car, a correction of the estimate or a forecast of Maps that
 * expires. The extra map's drop reads the figure every second, while the apps that follow the
 * broadcast (MG4Dash) kept the one of the last message and showed another number.
 *
 * It also repeats the last guidance while the phone follows a route without saying anything new:
 * Maps goes quiet when the car stands still, and MG4Dash takes 8 s of silence for the end of the
 * guidance and removes the map.
 *
 * Only while the phone says a route is followed, or the distance to the next stop is fresh, so that
 * guidance that stopped is not kept alive, and while the session lives. Main thread.
 */
internal class ArrivalFigureRefresh(
    /** The session lives and the phone sent a distance to the next stop lately. */
    private val guiding: () -> Boolean,
    private val percent: () -> Int?,
    private val send: () -> Unit,
    /** The session lives and the phone says a route is followed. */
    private val following: () -> Boolean = { false },
) {
    private val handler = Handler(Looper.getMainLooper())
    private var sent: Int? = null
    private var quietTicks = 0

    /** A broadcast went out with [percent]: watches for another figure from now on. */
    fun onSent(percent: Int?) {
        sent = percent
        quietTicks = 0
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            val following = following()
            if (!following && !guiding()) return
            // send() comes back through onSent, which plans the next look.
            if (percent() != sent || following && ++quietTicks >= REPEAT_TICKS) send() else handler.postDelayed(this, TICK_MS)
        }
    }

    companion object {
        /** As the drop's own reading (ClusterBlit). */
        const val TICK_MS = 1000L

        /** Well under the 8 s MG4Dash waits, even with one repeat late or lost. */
        const val REPEAT_TICKS = 3
    }
}
