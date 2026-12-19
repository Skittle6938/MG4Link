package com.andrerinas.openheadunit.hud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Another app that draws its own pages on the instrument cluster asks MG4Link to leave it free
 * (#116): two overlay windows there have no fixed order, the last one added covers the other.
 * The request lasts [HOLD_MS] unless repeated, so an app that stops while showing a page does not
 * keep MG4Link's map away. Any app may ask: nothing is read or given, only MG4Link's own windows
 * are hidden.
 */
internal object ClusterYield {
    const val ACTION = "com.allgo.app.androidauto.CLUSTER_YIELD"

    /** Boolean: true (default) to hide MG4Link's windows on the cluster, false to give them back. */
    const val EXTRA_HIDDEN = "hidden"

    const val HOLD_MS = 60_000L

    @Volatile private var untilMs: Long? = null

    /** Records a request; true when it changes what is shown. */
    fun request(hidden: Boolean, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val before = active(nowMs)
        untilMs = if (hidden) nowMs + HOLD_MS else null
        return before != hidden
    }

    /** Whether MG4Link's windows stay off the cluster. */
    fun active(nowMs: Long = SystemClock.elapsedRealtime()): Boolean = untilMs?.let { nowMs < it } == true

    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION) return
            val hidden = intent.getBooleanExtra(EXTRA_HIDDEN, true)
            if (request(hidden)) AppLog.i("ClusterYield: cluster ${if (hidden) "left to another app" else "given back"} (#116)")
        }
    }
}
