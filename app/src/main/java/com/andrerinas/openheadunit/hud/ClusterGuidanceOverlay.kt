package com.andrerinas.openheadunit.hud

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import com.andrerinas.openheadunit.utils.AppLog

/** The guidance the cluster's advanced guidance shows: the last one the navigation sent. */
internal object ClusterGuidance {
    /** Older than this, the guidance stopped or the link dropped. */
    const val FRESH_MS = 30_000L

    @Volatile var state: ClusterGuidanceCard.State? = null
        private set
    @Volatile var atMs = 0L
        private set

    private val listeners = java.util.concurrent.CopyOnWriteArraySet<Runnable>()
    fun listen(listener: Runnable) { listeners.add(listener) }
    fun forget(listener: Runnable) { listeners.remove(listener) }

    fun update(state: ClusterGuidanceCard.State, nowMs: Long = SystemClock.elapsedRealtime()) {
        val first = current(nowMs) == null
        this.state = state
        atMs = nowMs
        if (first) listeners.forEach { it.run() }
    }

    fun clear() { state = null }

    /**
     * Whether this car's cluster can show the advanced guidance: not the MG4 Standard's (SWI69),
     * whose bootloader leaves the cluster's video link off. A setting copied from another car or
     * phone does nothing there, and the car's own arrows stay.
     */
    val supported: Boolean by lazy {
        runCatching { !com.evsuite.hardware.FirmwareInfo.clusterVideoOff() }.getOrDefault(true)
    }

    fun on(settings: com.andrerinas.openheadunit.utils.Settings): Boolean = settings.clusterAdvancedGuidance && supported

    fun current(nowMs: Long = SystemClock.elapsedRealtime()): ClusterGuidanceCard.State? =
        state?.takeIf { nowMs - atMs <= FRESH_MS }
}

/**
 * The advanced guidance on the instrument cluster, in place of the extra map: a window on the
 * car's second display, in the free area right of the dials, holding [ClusterGuidanceCard]'s
 * picture on a transparent background. Shown while a route is guided, the cluster shows its
 * navigation page, the car is not in reverse and the screen is on.
 */
internal class ClusterGuidanceOverlay(context: Context, private val enabled: () -> Boolean) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val displays = this.context.getSystemService(DisplayManager::class.java)
    private val power = this.context.getSystemService(PowerManager::class.java)

    @Volatile private var tab: Int? = null
    @Volatile private var tabAtMs = 0L
    @Volatile private var gearRaw: Int? = null
    private var readPending = false
    private var pollAcquired = false
    private var windows: WindowManager? = null
    private var view: ImageView? = null
    private var side = 0
    private var drawn: Pair<ClusterGuidanceCard.State, Long>? = null
    private var drawGeneration = 0
    private var running = false

    // Only interrupt the idle wait. Keep the existing visibility checks and active poll rate.
    private val wake = Runnable {
        if (running && !pollAcquired && ClusterGuidance.current() != null) {
            main.removeCallbacks(tick)
            tick.run()
        }
    }
    private val firstGuidance = Runnable { main.post(wake) }

    fun start() = main.post {
        if (running) return@post
        running = true
        ClusterGuidance.listen(firstGuidance)
        tick.run()
    }

    fun stop() = main.post {
        running = false
        ClusterGuidance.forget(firstGuidance)
        main.removeCallbacks(tick)
        main.removeCallbacks(wake)
        hide()
        releasePoll()
    }

    fun close() = main.post {
        running = false
        ClusterGuidance.forget(firstGuidance)
        main.removeCallbacksAndMessages(null)
        hide()
        releasePoll()
    }

    private fun acquirePoll() {
        if (!pollAcquired) {
            pollAcquired = true
            ClusterPollHub.acquire(context)
        }
    }

    private fun releasePoll() {
        readPending = false
        if (pollAcquired) {
            pollAcquired = false
            ClusterPollHub.release()
        }
    }

    private val tick: Runnable = object : Runnable { override fun run() = tickOnce(this) }

    private fun tickOnce(self: Runnable) {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        val state = if (enabled() && !ClusterYield.active(ClusterYield.Page.NAVIGATION, now)) ClusterGuidance.current(now) else null
        if (state == null) {
            if (view != null) hide()
            releasePoll()
            main.postDelayed(self, IDLE_CHECK_MS)
            return
        }
        acquirePoll()
        if (!readPending) {
            readPending = true
            val posted = ClusterPollHub.postIo(context) {
                val snap = ClusterPollHub.readSnapshot(context)
                tab = snap.tab
                tabAtMs = snap.tabAtMs
                gearRaw = snap.gearRaw
                main.post { readPending = false }
            }
            if (!posted) readPending = false
        }
        val show = ClusterMapPolicy.visible(tab, now - tabAtMs, gearRaw, power?.isInteractive != false)
        if (show && view == null) show() else if (!show && view != null) hide()
        if (show) draw(state)
        main.postDelayed(self, TICK_MS)
    }

    /** Draws off the main thread when the guidance changed, or each minute for the arrival times. */
    private fun draw(state: ClusterGuidanceCard.State) {
        val v = view ?: return
        val minute = System.currentTimeMillis() / 60_000
        if (drawn == state to minute) return
        drawn = state to minute
        val gen = ++drawGeneration
        val renderSide = side
        val renderContext = v.context
        ClusterPollHub.postIo(context) {
            val bmp = ClusterGuidanceCard.render(renderContext, state, renderSide)
            main.post {
                if (gen == drawGeneration && view === v) {
                    v.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun clusterDisplay(): Display? {
        var other: Display? = null
        for (display in displays?.displays.orEmpty()) {
            if (display.displayId == Display.DEFAULT_DISPLAY || !display.isValid) continue
            val type = runCatching { Display::class.java.getMethod("getType").invoke(display) as Int }.getOrNull()
            if (type != null && type != 1 && type != 2) continue
            if (display.displayId == 1) return display
            if (type != null && other == null) other = display
        }
        return other
    }

    private fun show() {
        val display = clusterDisplay() ?: return
        val size = Point().also { display.getRealSize(it) }
        val bounds = ClusterMediaPolicy.bounds(size.x, size.y)
        if (bounds[2] == 0) return
        try {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java)
            val image = ImageView(displayContext)
            val params = WindowManager.LayoutParams(bounds[2], bounds[2],
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                x = bounds[0]; y = bounds[1]
                title = "MG4Link cluster guidance"
            }
            wm.addView(image, params)
            windows = wm
            view = image
            side = bounds[2]
            drawn = null
            AppLog.i("ClusterGuidance: advanced guidance shown on the cluster (display ${display.displayId}, side ${bounds[2]})")
        } catch (e: Exception) {
            AppLog.w("ClusterGuidance: cannot show the guidance on the cluster: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun hide() {
        val v = view ?: return
        runCatching { windows?.removeViewImmediate(v) }
        view = null
        windows = null
        drawn = null
        AppLog.i("ClusterGuidance: advanced guidance hidden on the cluster")
    }

    private companion object {
        const val TICK_MS = 500L
        const val IDLE_CHECK_MS = 2_000L
    }
}
