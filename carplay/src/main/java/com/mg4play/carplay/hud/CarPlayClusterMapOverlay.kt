package com.mg4play.carplay.hud

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicLong

/**
 * Displays CarPlay's instrument-cluster map (`stream 111`) inside a translucent `260×260`
 * `SurfaceView` on MG4 `display 1` when the cluster shows its navigation page, the car is not in
 * reverse, the screen is on, and no other app holds a navigation yield.
 *
 * Delegates the single `stream 111` [CarPlayClusterBlit] and `setClusterUiShown` visibility
 * callbacks to [CarPlayClusterStreamRouter], keeping all `display 1` polling, reverse-gear,
 * screen-on, and [CarPlayClusterYield] behavior intact.
 *
 * Completely dormant (zero `WindowManager` calls, zero polling, zero EGL) when no second physical
 * display exists (e.g. SWI69) or when [enabled] returns `false`.
 */
class CarPlayClusterMapOverlay(
    context: Context,
    private val router: CarPlayClusterStreamRouter,
    private val enabled: () -> Boolean,
    private val edgeFadeEnabled: () -> Boolean = { true },
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val power = this.context.getSystemService(PowerManager::class.java)

    private val lifecycleGen = AtomicLong(0L)

    @Volatile private var streamActive = false
    @Volatile private var closed = false
    @Volatile private var tab: Int? = null
    @Volatile private var tabAtMs = 0L
    @Volatile private var gearRaw: Int? = null
    @Volatile private var lastEdgeFade: Boolean? = null

    private var readPending = false
    private var pollAcquired = false
    private var running = false
    private var windows: WindowManager? = null
    private var view: SurfaceView? = null
    private var attachedSurface: Surface? = null

    private val yieldListener: () -> Unit = {
        main.post {
            if (running && !closed && streamActive) kickTick()
        }
    }

    init {
        CarPlayClusterYield.addListener(yieldListener)
    }

    /** Session started: becomes active if/when stream `111` opens and a cluster display exists. */
    fun start() {
        val gen = lifecycleGen.incrementAndGet()
        main.post {
            if (closed || lifecycleGen.get() != gen) return@post
            if (CarPlayClusterPollHub.findClusterDisplay(context) == null) return@post
            running = true
            if (streamActive) kickTick()
        }
    }

    /**
     * Session ended: synchronously detaches any cluster output surface from [router], then posts
     * UI hide and poll cleanup on the main thread.
     */
    fun stop() {
        val gen = lifecycleGen.incrementAndGet()
        streamActive = false
        router.detachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER)
        main.post {
            if (lifecycleGen.get() != gen) return@post
            running = false
            main.removeCallbacks(tick)
            tab = null
            tabAtMs = 0L
            gearRaw = null
            hide()
            releasePoll()
        }
    }

    /** Permanently closes this overlay. */
    fun close() {
        closed = true
        streamActive = false
        lifecycleGen.incrementAndGet()
        CarPlayClusterYield.removeListener(yieldListener)
        router.detachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER)
        main.post {
            running = false
            main.removeCallbacksAndMessages(null)
            hide()
            releasePoll()
        }
    }

    /**
     * Notifies this overlay that stream `111` (configured for the instrument cluster) started or
     * stopped on [router].
     */
    fun onStreamActiveChanged(active: Boolean) {
        if (!active) {
            streamActive = false
            main.post {
                if (!streamActive) {
                    main.removeCallbacks(tick)
                    hide()
                    releasePoll()
                }
            }
            return
        }

        if (closed || !enabled() || CarPlayClusterPollHub.findClusterDisplay(context) == null) {
            streamActive = false
            return
        }

        streamActive = true
        lastEdgeFade = edgeFadeEnabled()
        main.post {
            if (running && !closed && streamActive) kickTick()
        }
    }

    private fun kickTick() {
        main.removeCallbacks(tick)
        tick.run()
    }

    private fun acquirePoll() {
        if (!pollAcquired) {
            pollAcquired = true
            CarPlayClusterPollHub.acquire(context)
        }
    }

    private fun releasePoll() {
        readPending = false
        if (pollAcquired) {
            pollAcquired = false
            CarPlayClusterPollHub.release()
        }
    }

    private val tick: Runnable = object : Runnable {
        override fun run() = tickOnce(this)
    }

    private fun tickOnce(self: Runnable) {
        if (!running || closed) return
        if (!streamActive) {
            if (view != null) hide()
            releasePoll()
            return
        }
        if (!enabled() || CarPlayClusterPollHub.findClusterDisplay(context) == null) {
            if (view != null) hide()
            releasePoll()
            main.postDelayed(self, IDLE_CHECK_MS)
            return
        }

        val currentFade = edgeFadeEnabled()
        if (currentFade != lastEdgeFade) {
            lastEdgeFade = currentFade
            router.updateEdgeFade(onCluster = true, edgeFade = currentFade)
        }

        acquirePoll()
        val now = SystemClock.elapsedRealtime()
        if (!readPending) {
            readPending = true
            val posted = CarPlayClusterPollHub.postIo(context) {
                val snap = CarPlayClusterPollHub.readSnapshot(context)
                tab = snap.tab
                tabAtMs = snap.tabAtMs
                gearRaw = snap.gearRaw
                main.post { readPending = false }
            }
            if (!posted) readPending = false
        }

        val show = !CarPlayClusterYield.active(CarPlayClusterYield.Page.NAVIGATION, now) &&
            streamActive &&
            CarPlayClusterPolicy.mapVisible(
                tab = tab,
                tabAgeMs = now - tabAtMs,
                gearRaw = gearRaw,
                screenOn = power?.isInteractive != false,
            )
        if (show) {
            if (view == null) {
                show()
            } else {
                val currentSurface = attachedSurface
                if (
                    currentSurface != null &&
                    currentSurface.isValid &&
                    !router.isAttached(CarPlayClusterStreamRouter.OutputOwner.CLUSTER, currentSurface)
                ) {
                    router.attachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER, currentSurface)
                }
            }
        } else if (view != null) {
            hide()
        }
        main.postDelayed(self, TICK_MS)
    }

    @Suppress("DEPRECATION")
    private fun show() {
        if (!running || !streamActive || closed) return
        val display = CarPlayClusterPollHub.findClusterDisplay(context) ?: return
        val size = Point().also { display.getRealSize(it) }
        val bounds = CarPlayClusterPolicy.bounds(size.x, size.y)
        if (bounds[2] == 0) return
        try {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java) ?: return
            val surfaceView = SurfaceView(displayContext)
            surfaceView.holder.setFormat(PixelFormat.TRANSLUCENT)
            surfaceView.setZOrderOnTop(true)
            surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    if (!enabled() || !streamActive || closed) return
                    attachedSurface = holder.surface
                    router.attachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER, holder.surface)
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    val s = attachedSurface ?: holder.surface
                    attachedSurface = null
                    router.detachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER, s)
                }
            })
            val params = WindowManager.LayoutParams(
                bounds[2],
                bounds[2],
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = bounds[0]
                y = bounds[1]
                title = "MG4Play cluster map"
            }
            wm.addView(surfaceView, params)
            windows = wm
            view = surfaceView
            Log.i(TAG, "Cluster map shown (display ${display.displayId}, side ${bounds[2]})")
        } catch (e: Exception) {
            Log.w(TAG, "Cannot show cluster map: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun hide() {
        val v = view
        if (v != null) {
            val s = attachedSurface ?: v.holder.surface
            attachedSurface = null
            if (s != null) {
                router.detachOutput(CarPlayClusterStreamRouter.OutputOwner.CLUSTER, s)
            }
            runCatching { windows?.removeViewImmediate(v) }
            view = null
            windows = null
            Log.i(TAG, "Cluster map hidden")
        }
    }

    private companion object {
        const val TAG = "MG4PlayClusterMap"
        const val TICK_MS = 250L
        const val IDLE_CHECK_MS = 2_000L
    }
}
