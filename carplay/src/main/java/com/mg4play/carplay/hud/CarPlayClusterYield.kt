package com.mg4play.carplay.hud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Allows another app that draws its own pages on the MG4 instrument cluster (`MG4Dash`, `MG4Radio`,
 * 360 camera, etc.) to ask MG4Play to yield its cluster overlay windows temporarily.
 *
 * Listens for BOTH Android Auto's established broadcast action (`com.allgo.app.androidauto.CLUSTER_YIELD`)
 * and CarPlay's own action (`com.allgo.carplay.service.CLUSTER_YIELD`), with a 60-second watchdog
 * hold per page (`MEDIA`, `NAVIGATION`) so a crashed caller never suppresses MG4Play indefinitely.
 */
object CarPlayClusterYield {
    private const val TAG = "MG4PlayClusterYield"

    const val ACTION_ANDROID_AUTO = "com.allgo.app.androidauto.CLUSTER_YIELD"
    const val ACTION_CARPLAY = "com.allgo.carplay.service.CLUSTER_YIELD"
    val ACTIONS: Set<String> = setOf(ACTION_ANDROID_AUTO, ACTION_CARPLAY)

    /** Boolean: true (default) to hide MG4Play's windows on the cluster, false to restore them. */
    const val EXTRA_HIDDEN = "hidden"

    /** String: `"media"` or `"navigation"`; both pages when omitted or unrecognized. */
    const val EXTRA_PAGE = "page"

    const val HOLD_MS = 60_000L

    enum class Page { MEDIA, NAVIGATION }

    private val untilMs = ConcurrentHashMap<Page, Long>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }

    /** Returns the [Page] set named by [EXTRA_PAGE]. */
    fun pages(name: String?): Set<Page> = when (name) {
        "media" -> setOf(Page.MEDIA)
        "navigation" -> setOf(Page.NAVIGATION)
        else -> Page.entries.toSet()
    }

    /** Records a yield/restore request; returns true when effective visibility changed. */
    fun request(
        hidden: Boolean,
        pages: Set<Page> = pages(null),
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean {
        val changed = pages.any { active(it, nowMs) != hidden }
        for (page in pages) {
            if (hidden) untilMs[page] = nowMs + HOLD_MS else untilMs.remove(page)
        }
        return changed
    }

    /** Pure-JVM entry point handling a yield broadcast action and its extras. */
    fun onBroadcast(
        action: String?,
        hidden: Boolean = true,
        page: String? = null,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean {
        if (action !in ACTIONS) return false
        val changed = request(hidden, pages(page), nowMs)
        if (changed) notifyListeners()
        return changed
    }

    /** True while MG4Play must hide its cluster overlay on [page]. */
    fun active(page: Page, nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        untilMs[page]?.let { nowMs < it } == true

    /** Clears all active yield holds (used on teardown or in tests). */
    fun clear() {
        untilMs.clear()
        listeners.clear()
    }

    /** IntentFilter matching both Android Auto and CarPlay cluster-yield broadcast actions. */
    fun intentFilter(): IntentFilter = IntentFilter().apply {
        addAction(ACTION_ANDROID_AUTO)
        addAction(ACTION_CARPLAY)
    }

    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action !in ACTIONS) return
            val hidden = intent.getBooleanExtra(EXTRA_HIDDEN, true)
            val pageName = intent.getStringExtra(EXTRA_PAGE)
            if (onBroadcast(action, hidden, pageName)) {
                val targetPages = pages(pageName)
                Log.i(
                    TAG,
                    "${targetPages.joinToString(" and ") { it.name.lowercase() }} " +
                        "${if (hidden) "left to another app" else "given back"} (action=$action)",
                )
            }
        }
    }
}
