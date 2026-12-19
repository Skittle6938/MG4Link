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
 * keep MG4Link's map away. Any app may ask: nothing is read or given, only MG4Link's own output
 * there stops. The cluster's two pages are asked for apart or together: an app can take the media
 * page and leave the map.
 */
internal object ClusterYield {
    const val ACTION = "com.allgo.app.androidauto.CLUSTER_YIELD"

    /** Boolean: true (default) to hide MG4Link's windows on the cluster, false to give them back. */
    const val EXTRA_HIDDEN = "hidden"

    /** String: the page asked for, "media" or "navigation"; both without it or with another value. */
    const val EXTRA_PAGE = "page"

    const val HOLD_MS = 60_000L

    enum class Page { MEDIA, NAVIGATION }

    private val untilMs = java.util.concurrent.ConcurrentHashMap<Page, Long>()

    /** The pages a broadcast's [EXTRA_PAGE] names. */
    fun pages(name: String?): Set<Page> = when (name) {
        "media" -> setOf(Page.MEDIA)
        "navigation" -> setOf(Page.NAVIGATION)
        else -> Page.values().toSet()
    }

    /** Records a request; true when it changes what is shown. */
    fun request(hidden: Boolean, pages: Set<Page> = pages(null), nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val changed = pages.any { active(it, nowMs) != hidden }
        for (page in pages) if (hidden) untilMs[page] = nowMs + HOLD_MS else untilMs.remove(page)
        return changed
    }

    /** Whether MG4Link shows nothing on the cluster's [page]. */
    fun active(page: Page, nowMs: Long = SystemClock.elapsedRealtime()): Boolean = untilMs[page]?.let { nowMs < it } == true

    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION) return
            val hidden = intent.getBooleanExtra(EXTRA_HIDDEN, true)
            val pages = pages(intent.getStringExtra(EXTRA_PAGE))
            if (request(hidden, pages)) AppLog.i("ClusterYield: ${pages.joinToString(" and ") { it.name.lowercase() }} ${if (hidden) "left to another app" else "given back"} (#116)")
        }
    }
}
