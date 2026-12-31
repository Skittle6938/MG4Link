package com.mg4play.carplay.hud

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import com.evsuite.hardware.EVHardware
import java.lang.reflect.Method

/**
 * Shared single-thread cluster poller & Android Car connection for [CarPlayClusterMapOverlay]
 * and [CarPlayClusterMediaOverlay].
 *
 * Starts lazily when at least one cluster overlay is active, shares a 200 ms cached snapshot of
 * `(tab, gearRaw)` across overlays, and tears down its thread and Car service connection as soon
 * as no overlay holds a reference.
 */
object CarPlayClusterPollHub {
    data class Snapshot(val tab: Int?, val tabAtMs: Long, val gearRaw: Int?)

    private const val CACHE_TTL_MS = 200L
    private const val DISPLAY_TYPE_BUILT_IN = 1
    private const val DISPLAY_TYPE_HDMI = 2

    private val lock = Any()
    private var refs = 0
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: CarPlayClusterTabReader? = null

    @Volatile
    private var lastSnap = Snapshot(null, 0L, null)

    @Volatile
    private var lastReadMs = 0L

    /**
     * Returns the car's physical instrument-cluster display (`displayId == 1` preferred, built-in
     * or HDMI only — ignoring virtual/overlay displays), or `null` on head units without a second
     * physical display (such as SWI69).
     */
    fun findClusterDisplay(context: Context): Display? {
        val displays = context.applicationContext.getSystemService(DisplayManager::class.java)
            ?: return null
        var other: Display? = null
        for (display in displays.displays.orEmpty()) {
            if (display.displayId == Display.DEFAULT_DISPLAY || !display.isValid) continue
            val type = runCatching {
                Display::class.java.getMethod("getType").invoke(display) as? Int
            }.getOrNull()
            if (type != null && type != DISPLAY_TYPE_BUILT_IN && type != DISPLAY_TYPE_HDMI) continue
            if (display.displayId == 1) return display
            if (type != null && other == null) other = display
        }
        return other
    }

    fun acquire(context: Context) {
        synchronized(lock) {
            refs++
            if (thread == null) {
                val t = HandlerThread("carplay-cluster-poll").apply { start() }
                thread = t
                handler = Handler(t.looper)
                reader = CarPlayClusterTabReader(context.applicationContext)
            }
        }
    }

    fun release() {
        val toCloseReader: CarPlayClusterTabReader?
        val toQuitThread: HandlerThread?
        val toPostHandler: Handler?
        synchronized(lock) {
            if (refs <= 0) return
            refs--
            if (refs > 0) return
            toCloseReader = reader
            toQuitThread = thread
            toPostHandler = handler
            reader = null
            thread = null
            handler = null
            lastSnap = Snapshot(null, 0L, null)
            lastReadMs = 0L
        }
        toPostHandler?.post {
            toCloseReader?.close()
            toQuitThread?.quitSafely()
        }
    }

    fun postIo(context: Context, block: () -> Unit): Boolean {
        val h = synchronized(lock) {
            if (handler == null && refs > 0) {
                val t = HandlerThread("carplay-cluster-poll").apply { start() }
                thread = t
                handler = Handler(t.looper)
                reader = CarPlayClusterTabReader(context.applicationContext)
            }
            handler
        }
        return h?.post(block) == true
    }

    /** IO thread only. Returns a snapshot cached for up to 200 ms across active cluster overlays. */
    fun readSnapshot(context: Context): Snapshot {
        val now = SystemClock.elapsedRealtime()
        if (now - lastReadMs < CACHE_TTL_MS && lastReadMs != 0L) return lastSnap
        val activeReader = synchronized(lock) {
            if (Thread.currentThread() !== thread) return lastSnap
            reader
        } ?: return lastSnap
        val newTab = activeReader.read()
        val tabAt = if (newTab != null) SystemClock.elapsedRealtime() else lastSnap.tabAtMs
        val newGear = runCatching { EVHardware.getGearRaw() }.getOrNull()
        val snap = Snapshot(newTab ?: lastSnap.tab, tabAt, newGear)
        lastSnap = snap
        lastReadMs = SystemClock.elapsedRealtime()
        return snap
    }
}

/**
 * Reads `IPK_CLUSTER_TAB_BTN_STS` (`0x21407b18`) via `android.car.Car`, trying
 * `vendorinstrumentcluster` first and falling back to `property`. Reflection handles are cached
 * per class so polling never repeats `Class.getMethod` lookups. IO thread only.
 */
internal class CarPlayClusterTabReader(private val context: Context) {
    private var car: Any? = null
    @Volatile private var cluster: Any? = null
    @Volatile private var properties: Any? = null
    private var getCarManagerMethod: Method? = null
    @Volatile private var getGlobalPropMethod: Method? = null
    @Volatile private var getPropMethod: Method? = null
    private var propStatusMethod: Method? = null
    private var propValueMethod: Method? = null
    private var propValueClass: Class<*>? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            cluster = null
            properties = null
            getGlobalPropMethod = null
            getPropMethod = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cluster = null
            properties = null
            getGlobalPropMethod = null
            getPropMethod = null
        }
    }

    fun read(): Int? = try {
        val c = car ?: Class.forName("android.car.Car").let { type ->
            val created = type.getMethod("createCar", Context::class.java, ServiceConnection::class.java)
                .invoke(null, context, connection) ?: return null
            type.getMethod("connect").invoke(created)
            getCarManagerMethod = type.getMethod("getCarManager", String::class.java)
            created
        }.also { car = it }
        val manager = getCarManagerMethod
            ?: c.javaClass.getMethod("getCarManager", String::class.java).also { getCarManagerMethod = it }
        if (cluster == null) {
            cluster = runCatching { manager.invoke(c, "vendorinstrumentcluster") }.getOrNull()
        }
        readFrom(cluster, vendor = true) ?: run {
            if (properties == null) {
                properties = runCatching { manager.invoke(c, "property") }.getOrNull()
            }
            readFrom(properties, vendor = false)
        }
    } catch (_: Throwable) {
        null
    }

    private fun readFrom(manager: Any?, vendor: Boolean): Int? {
        manager ?: return null
        val method = if (vendor) {
            getGlobalPropMethod ?: runCatching {
                manager.javaClass.getMethod(
                    "getGlobalProperty",
                    Class::class.java,
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull()?.also { getGlobalPropMethod = it }
        } else {
            getPropMethod ?: runCatching {
                manager.javaClass.getMethod(
                    "getProperty",
                    Class::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull()?.also { getPropMethod = it }
        } ?: return null

        val areas = if (vendor) intArrayOf(0) else intArrayOf(0x1000000, 0)
        for (area in areas) {
            try {
                var value: Any? = if (vendor) {
                    method.invoke(manager, Integer::class.java, CarPlayClusterPolicy.TAB_PROPERTY)
                } else {
                    method.invoke(manager, Integer::class.java, CarPlayClusterPolicy.TAB_PROPERTY, area)
                }
                val raw = value
                if (raw != null && raw !is Int) {
                    val cls = raw.javaClass
                    if (propValueClass !== cls) {
                        propValueClass = cls
                        propStatusMethod = runCatching { cls.getMethod("getStatus") }.getOrNull()
                        propValueMethod = runCatching { cls.getMethod("getValue") }.getOrNull()
                    }
                    val status = runCatching { propStatusMethod?.invoke(raw) as? Int }.getOrNull()
                    if (status != null && status != 0) continue
                    value = propValueMethod?.invoke(raw)
                }
                if (value is Int && value in 0..7) return value
            } catch (_: Exception) {
                // Ignore transient IPC read errors on unsupported areas.
            }
        }
        return null
    }

    fun close() {
        runCatching { car?.javaClass?.getMethod("disconnect")?.invoke(car) }
        car = null
        cluster = null
        properties = null
        getCarManagerMethod = null
        getGlobalPropMethod = null
        getPropMethod = null
        propStatusMethod = null
        propValueMethod = null
        propValueClass = null
    }
}
