package com.andrerinas.openheadunit.aap

import android.os.Handler
import android.os.Looper

/**
 * Sends the guidance again when the battery at arrival changes between two navigation messages of
 * the phone: a new reading of the car, a correction of the estimate or a forecast of Maps that
 * expires. The extra map's drop reads the figure every second, while the apps that follow the
 * broadcast (MG4Dash) kept the one of the last message and showed another number.
 *
 * Only while the distance to the next stop is fresh, so that guidance that stopped is not kept
 * alive, and while the session lives. Main thread.
 */
internal class ArrivalFigureRefresh(
    /** The session lives and the phone sent a distance to the next stop lately. */
    private val guiding: () -> Boolean,
    private val percent: () -> Int?,
    private val send: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var sent: Int? = null

    /** A broadcast went out with [percent]: watches for another figure from now on. */
    fun onSent(percent: Int?) {
        sent = percent
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (!guiding()) return
            // send() comes back through onSent, which plans the next look.
            if (percent() != sent) send() else handler.postDelayed(this, TICK_MS)
        }
    }

    companion object {
        /** As the drop's own reading (ClusterBlit). */
        const val TICK_MS = 1000L
    }
}
