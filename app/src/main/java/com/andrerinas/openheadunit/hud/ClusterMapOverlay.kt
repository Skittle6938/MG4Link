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
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import com.andrerinas.openheadunit.aap.ClusterVideo
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Android Auto's reduced map on the instrument cluster itself (#77), on the cluster's navigation
 * page: a window on the car's second display, in the free area right of the dials, holding a
 * SurfaceView the cluster stream ([ClusterVideo]) is decoded into. Shown while the stream runs,
 * the cluster shows its navigation page, the car is not in reverse and the screen is on.
 */
internal class ClusterMapOverlay(
    context: Context,
    private val enabled: () -> Boolean,
    /** The battery-at-arrival label over the map (#86). */
    private val arrivalLabel: () -> Boolean = { false },
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("cluster-map").also { it.start() }
    private val io = Handler(thread.looper)
    private val displays = this.context.getSystemService(DisplayManager::class.java)
    private val power = this.context.getSystemService(PowerManager::class.java)
    private val tabReader = ClusterTabReader(this.context)

    @Volatile private var tab: Int? = null
    @Volatile private var tabAtMs = 0L
    @Volatile private var gearRaw: Int? = null
    private var readPending = false
    private var windows: WindowManager? = null
    private var view: SurfaceView? = null
    private var label: android.widget.TextView? = null
    private var labelWindows: WindowManager? = null
    private var mapBounds: IntArray? = null
    private var displaySize: Point? = null
    private var running = false

    /** A session started: watch for the stream and the cluster's page. */
    fun start() = main.post {
        if (running) return@post
        running = true
        tick.run()
    }

    /** The session ended. */
    fun stop() = main.post {
        running = false
        main.removeCallbacks(tick)
        hide()
    }

    fun close() = main.post {
        running = false
        main.removeCallbacksAndMessages(null)
        hide()
        io.post { tabReader.close(); thread.quitSafely() }
    }

    private val tick: Runnable = object : Runnable { override fun run() = tickOnce(this) }
    private val tickSelf get() = tick

    private fun tickOnce(self: Runnable) {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        if (!readPending) {
            readPending = true
            io.post {
                tab = tabReader.read()?.also { tabAtMs = SystemClock.elapsedRealtime() }
                gearRaw = runCatching { com.evsuite.hardware.EVHardware.getGearRaw() }.getOrNull()
                main.post { readPending = false }
            }
        }
        val show = enabled() && ClusterVideo.active && ClusterMapPolicy.visible(tab, now - tabAtMs, gearRaw,
            power?.isInteractive != false)
        if (show && view == null) show() else if (!show && view != null) hide()
        updateLabel()
        main.postDelayed(self, TICK_MS)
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
            val surfaceView = SurfaceView(displayContext)
            surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) { ClusterVideo.setTile(holder.surface) }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                // Synchronous: nothing renders on the surface once this returns.
                override fun surfaceDestroyed(holder: SurfaceHolder) { ClusterVideo.setTile(null) }
            })
            val params = WindowManager.LayoutParams(bounds[2], bounds[2],
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE).apply {
                gravity = Gravity.TOP or Gravity.START
                x = bounds[0]; y = bounds[1]
                title = "MG4Link cluster map"
            }
            wm.addView(surfaceView, params)
            windows = wm
            view = surfaceView
            mapBounds = bounds
            displaySize = size
            AppLog.i("ClusterMap: map shown on the cluster (display ${display.displayId}, side ${bounds[2]}) (#77)")
        } catch (e: Exception) {
            AppLog.w("ClusterMap: cannot show the map on the cluster: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * MG4Link's estimate of the battery at the next stop (#86), in its own small window over the
     * bottom right of the map: "≈ 42 %". Not Maps' figure, which the phone does not send.
     */
    private fun updateLabel() {
        val bounds = mapBounds
        val size = displaySize
        val value = if (view != null && bounds != null && arrivalLabel()) {
            ArrivalBattery.remaining()?.let { meters ->
                com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.snapshot()?.takeIf { !it.demo }?.let {
                    ArrivalBattery.estimate(it.batteryPercent, it.rangeKm, meters)
                }
            }
        } else null
        if (value == null || bounds == null || size == null) {
            removeLabel()
            return
        }
        val text = context.getString(com.andrerinas.openheadunit.R.string.cluster_arrival_value, value)
        label?.let {
            if (it.text.toString() != text) it.text = mapsStyle(text)
            return
        }
        val display = clusterDisplay() ?: return
        try {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java)
            val scale = bounds[2] / 260f
            val textView = android.widget.TextView(displayContext).apply {
                this.text = mapsStyle(text)
                setTextColor(android.graphics.Color.WHITE)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 15f * scale)
                includeFontPadding = false
                setPadding(Math.round(10 * scale), Math.round(4 * scale), Math.round(10 * scale), Math.round(5 * scale))
                // As Maps' own chips in its dark theme: grey surface, thin outline, fully rounded.
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(LABEL_BACKGROUND)
                    setStroke(maxOf(1, Math.round(scale)), LABEL_OUTLINE)
                    cornerRadius = 100f * scale
                }
            }
            val offsets = ArrivalBattery.offsets(size.x, size.y, bounds[0], bounds[1], bounds[2])
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                x = offsets[0]; y = offsets[1]
                title = "MG4Link cluster arrival battery"
            }
            wm.addView(textView, params)
            label = textView
            labelWindows = wm
            AppLog.i("ClusterMap: battery at arrival shown on the cluster (#86)")
        } catch (e: Exception) {
            AppLog.w("ClusterMap: cannot show the battery at arrival: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** The "≈" in Maps' secondary text colour, the figure in white. */
    private fun mapsStyle(text: String): CharSequence {
        val i = text.indexOf('≈')
        if (i < 0) return text
        return android.text.SpannableString(text).apply {
            setSpan(android.text.style.ForegroundColorSpan(LABEL_SECONDARY), i, i + 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun removeLabel() {
        val v = label ?: return
        runCatching { labelWindows?.removeViewImmediate(v) }
        label = null
        labelWindows = null
    }

    private fun hide() {
        removeLabel()
        mapBounds = null
        displaySize = null
        val v = view ?: return
        runCatching { windows?.removeViewImmediate(v) }
        view = null
        windows = null
        ClusterVideo.setTile(null)
        AppLog.i("ClusterMap: map hidden on the cluster")
    }

    private companion object {
        const val TICK_MS = 250L
        /** Google Maps' dark theme: surface, outline and secondary text. */
        const val LABEL_BACKGROUND = 0xF2202124.toInt()
        const val LABEL_OUTLINE = 0xFF3C4043.toInt()
        const val LABEL_SECONDARY = 0xFF9AA0A6.toInt()
    }
}

/** When Android Auto's map shows on the cluster's navigation page (#77). Pure, so it can be tested. */
internal object ClusterMapPolicy {
    const val TAB_NAVIGATION = 1

    fun visible(tab: Int?, tabAgeMs: Long, gearRaw: Int?, screenOn: Boolean): Boolean =
        screenOn && tab == TAB_NAVIGATION && tabAgeMs <= ClusterMediaPolicy.TAB_FRESH_MS &&
            gearRaw != ClusterMediaPolicy.RAW_REVERSE
}
