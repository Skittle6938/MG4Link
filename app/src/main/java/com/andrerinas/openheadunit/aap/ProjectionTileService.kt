package com.andrerinas.openheadunit.aap

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.Surface
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Lets an app holding [PERMISSION] (signature) lend MG4Link a surface for an Android Auto picture:
 * a map tile on a home screen (#82).
 *
 * The contract, agreed with MG4 Dash:
 * - The app sends the exact size of its surface, in pixels, and shows the surface as it is: no
 *   scaling, no cropping on its side.
 * - With the extra map on and shown in the app's tile (#77), MG4Link has the phone draw the map at
 *   exactly that size and copies it pixel for pixel: never cut, never stretched. The phone reads the
 *   size when it connects, so a new size takes one reconnection, a few seconds after it settles;
 *   until then the picture of the previous size is fitted whole into the new surface, with one
 *   scale for both axes.
 * - Otherwise the tile shows the main Android Auto picture while MG4Link's own projection screen is
 *   not in front, as before.
 *
 * Plain binder calls, no AIDL, on [DESCRIPTOR]:
 * - [TX_ATTACH] (synchronous, returns at once, never waits for the phone): an int 1 then the
 *   Surface (Surface.writeToParcel), then a client binder, then the surface's width and height in
 *   pixels. Replies with an int: 1 when a live picture goes on the surface right away (the map's
 *   last frame, even fitted from another size), else 0 and [CB_STATE] follows. A size that
 *   changes, even without a new surface, is a [TX_DETACH] then a new [TX_ATTACH].
 * - [CB_STATE] on the client binder (one-way): showing 0/1, then the width and height of the
 *   picture drawn. Showing 1 as long as a picture is on the surface, including the previous size's
 *   during a size change; 0 only when there is none. The client's death takes the surface back.
 * - [TX_DETACH] (synchronous, a few milliseconds): takes the surface back. Once it returns nothing
 *   renders on it any more: call it from SurfaceHolder.Callback.surfaceDestroyed, before returning.
 *
 * One tile at a time: a new attach replaces the previous one.
 */
class ProjectionTileService : Service() {

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TX_ATTACH && code != TX_DETACH) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                TX_ATTACH -> {
                    val surface = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                    val client = data.readStrongBinder()
                    val size = if (data.dataAvail() >= 8) data.readInt() to data.readInt() else 0 to 0
                    attachedSize = size
                    rememberSize(size.first, size.second)
                    if (surface == null || !surface.isValid) {
                        reply?.writeInt(0)
                        return true
                    }
                    attach(surface, client)
                    reply?.writeInt(if (showing) 1 else 0)
                }
                TX_DETACH -> {
                    detach("detached by the app")
                    reply?.writeInt(0)
                }
            }
            return true
        }
    }

    companion object {
        const val PERMISSION = "com.allgo.app.androidauto.permission.PROJECTION_TILE"
        const val DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTile"
        const val TX_ATTACH = IBinder.FIRST_CALL_TRANSACTION
        const val TX_DETACH = IBinder.FIRST_CALL_TRANSACTION + 1
        const val CB_DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTileClient"
        const val CB_STATE = IBinder.FIRST_CALL_TRANSACTION

        private val lock = Any()
        private var client: IBinder? = null
        private var deathRecipient: IBinder.DeathRecipient? = null
        @Volatile private var showing = false
        /** The size the attached tile gave in its ATTACH; 0 x 0 when it gave none. */
        @Volatile private var attachedSize = 0 to 0
        /** What the tile shows now. */
        @Volatile private var source = ProjectionTilePolicy.Source.NONE
        /** Until when a stopped map leaves the tile marked as showing: our own reconnection brings it back. */
        @Volatile private var holdUntilMs = 0L
        private var lastSizeReconnectMs = 0L

        private fun decoder() = App.instance?.let { App.provide(it).videoDecoder }
        private fun settings() = App.instance?.let { App.provide(it).settings }
        private var surface: Surface? = null

        /** The extra map is on, not refused by the phone, and shown in the lent tile. */
        private fun mapForTile(): Boolean =
            settings()?.let { it.mapTarget == Settings.MAP_TARGET_DASH && it.extraMapDeclared } == true

        private fun rememberSize(width: Int, height: Int) {
            val settings = settings() ?: return
            if (width <= 0 || height <= 0) return
            if (settings.tileWidth != width || settings.tileHeight != height) {
                settings.tileWidth = width
                settings.tileHeight = height
                ClusterLog.i("tile of ${width}x$height")
            }
            // The phone reads the cluster display's size when it connects: a tile of another size
            // (another layout or place in MG4 Dash) needs a new connection, once it settles.
            handler.removeCallbacks(reconnectForSize)
            if (ProjectionTilePolicy.needsReconnect(mapForTile(), ClusterSinkProbe.declaredLayout, settings.extraMapLayout)) {
                handler.postDelayed(reconnectForSize, ProjectionTilePolicy.RECONNECT_SETTLE_MS)
            }
        }

        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private val reconnectForSize = object : Runnable {
            override fun run() {
                val app = App.instance ?: return
                val settings = App.provide(app).settings
                // Not connected: the next connection declares the new size by itself.
                if (!App.provide(app).commManager.isConnected) return
                if (!ProjectionTilePolicy.needsReconnect(mapForTile(), ClusterSinkProbe.declaredLayout, settings.extraMapLayout)) return
                val now = SystemClock.elapsedRealtime()
                val wait = ProjectionTilePolicy.reconnectDelay(now, lastSizeReconnectMs)
                if (wait > 0) {
                    handler.postDelayed(this, wait)
                    return
                }
                lastSizeReconnectMs = now
                // The picture stays on the tile while the phone comes back with the new size.
                if (showing && source == ProjectionTilePolicy.Source.MAP) {
                    holdUntilMs = now + ProjectionTilePolicy.HOLD_MS
                    handler.postDelayed(endHold, ProjectionTilePolicy.HOLD_MS)
                }
                ProjectionReconnect.reconnect(app, "the tile's new size (${settings.tileWidth}x${settings.tileHeight})")
            }
        }

        /** The reconnection for a new size did not bring the map back in time: say so. */
        private val endHold = Runnable {
            holdUntilMs = 0L
            if (showing && source != ProjectionTilePolicy.Source.MAIN && !ClusterVideo.active) notify(false, 0, 0)
        }

        private val routeAgain = Runnable { routeTile() }


        /**
         * Gives the tile to the stream it should show: the cluster map, the main picture, or nothing
         * yet. True when the map's last picture goes on the tile right away.
         */
        private fun routeTile(): Boolean {
            val tile = synchronized(lock) { surface }
            val decoder = decoder()
            val mapTarget = settings()?.mapTarget == Settings.MAP_TARGET_DASH
            val wanted = if (tile == null) ProjectionTilePolicy.Source.NONE else ProjectionTilePolicy.source(
                mapForTile(), ClusterVideo.active, ClusterVideo.ranThisSession,
                ClusterSinkProbe.declaredAgoMs(SystemClock.elapsedRealtime()))
            if (wanted != source) AppLog.i("ProjectionTile: the tile shows ${wanted.name.lowercase()}")
            source = wanted
            return when (wanted) {
                ProjectionTilePolicy.Source.MAP -> {
                    decoder?.setTile(null)
                    ClusterVideo.setTile(tile)
                }
                ProjectionTilePolicy.Source.MAIN -> {
                    // With the map on the car's own cluster, the cluster stream is not the tile's.
                    if (mapTarget) ClusterVideo.setTile(null)
                    decoder?.setTile(tile)
                    false
                }
                ProjectionTilePolicy.Source.NONE -> {
                    if (mapTarget) ClusterVideo.setTile(null)
                    decoder?.setTile(null)
                    false
                }
            }
        }

        init {
            ClusterVideo.listener = { on -> if (on) onMapShowing() else onMapStopped() }
            ClusterVideo.onRunning = { routeTile() }
            // A new session: the map is coming, the tile waits for it rather than flash the main
            // picture cut to its shape; if no map came in time, the main picture after all.
            ClusterSinkProbe.onDeclared = {
                routeTile()
                handler.removeCallbacks(routeAgain)
                handler.postDelayed(routeAgain, ProjectionTilePolicy.MAP_WAIT_MS + 200)
            }
        }

        private fun onMapShowing() {
            if (source != ProjectionTilePolicy.Source.MAP) return
            holdUntilMs = 0L
            handler.removeCallbacks(endHold)
            val (width, height) = ClusterVideo.picture ?: (0 to 0)
            val (tileWidth, tileHeight) = attachedSize
            ClusterLog.i("tile ${tileWidth}x$tileHeight shows the map at ${width}x$height" +
                if (tileWidth == width && tileHeight == height) ", exact" else ", fitted until the phone reconnects")
            notify(true, width, height)
        }

        /** The map left the tile: the stream stopped, or the tile was taken back. */
        private fun onMapStopped() {
            if (source != ProjectionTilePolicy.Source.MAP) return
            val held = ProjectionTilePolicy.holdShowing(SystemClock.elapsedRealtime(), holdUntilMs)
            if (!held) notify(false, 0, 0)
            routeTile()
        }

        private fun attach(surface: Surface, newClient: IBinder?) {
            val decoder = decoder() ?: return
            synchronized(lock) {
                unlink()
                client = newClient
                deathRecipient = newClient?.let { binder ->
                    IBinder.DeathRecipient { detach("the app holding the tile died") }.also {
                        runCatching { binder.linkToDeath(it, 0) }
                    }
                }
            }
            // Nothing is drawn on a surface just lent.
            showing = false
            decoder.tileListener = { on, width, height ->
                if (source == ProjectionTilePolicy.Source.MAIN) notify(on, width, height)
            }
            AppLog.i("ProjectionTile: surface lent by another app (#82)")
            synchronized(lock) { this.surface = surface }
            // The map's last picture is drawn on the new surface at once: the reply says so, and
            // the app's placeholder never shows between a detach and an attach.
            if (routeTile()) showing = true
        }

        private fun detach(why: String) {
            val decoder = decoder()
            synchronized(lock) { unlink(); client = null; surface = null }
            source = ProjectionTilePolicy.Source.NONE
            holdUntilMs = 0L
            handler.removeCallbacks(endHold)
            if (settings()?.mapTarget == Settings.MAP_TARGET_DASH) ClusterVideo.setTile(null)
            decoder?.setTile(null)
            showing = false
            AppLog.i("ProjectionTile: surface taken back ($why) (#82)")
        }

        private fun unlink() {
            val c = client ?: return
            deathRecipient?.let { runCatching { c.unlinkToDeath(it, 0) } }
            deathRecipient = null
        }

        private fun notify(on: Boolean, width: Int, height: Int) {
            showing = on
            val c = synchronized(lock) { client } ?: return
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(CB_DESCRIPTOR)
                data.writeInt(if (on) 1 else 0)
                data.writeInt(width)
                data.writeInt(height)
                c.transact(CB_STATE, data, null, IBinder.FLAG_ONEWAY)
            } catch (e: Exception) {
                AppLog.w("ProjectionTile: could not tell the app: ${e.message}")
            } finally {
                data.recycle()
            }
        }
    }
}

/** What the lent tile shows and when the phone must connect again: the decisions, without Android. */
internal object ProjectionTilePolicy {
    enum class Source { MAP, MAIN, NONE }

    /** A session that declared the cluster display gets this long to start its stream. */
    const val MAP_WAIT_MS = 8_000L
    /** A new tile size must hold this long before the phone is made to connect again. */
    const val RECONNECT_SETTLE_MS = 2_000L
    /** At most one reconnection for a size in this time: each one cuts the sound for a moment. */
    const val RECONNECT_MIN_INTERVAL_MS = 20_000L
    /** How long the tile stays marked as showing while our own reconnection brings the map back. */
    const val HOLD_MS = 15_000L

    /**
     * [mapForTile]: the extra map is on and meant for the tile. Then the tile shows the map as soon
     * as its stream runs, and nothing before: the main picture has another shape and would be cut.
     * A stream that ran this session and stopped is coming back (a decoder restart): nothing either.
     * Only a session that declared the map and never got a stream after [MAP_WAIT_MS] falls back
     * to the main picture, rather than leave the tile empty for good.
     */
    fun source(mapForTile: Boolean, mapRunning: Boolean, mapRanThisSession: Boolean, declaredAgoMs: Long?): Source = when {
        !mapForTile -> Source.MAIN
        mapRunning -> Source.MAP
        mapRanThisSession -> Source.NONE
        declaredAgoMs != null && declaredAgoMs >= MAP_WAIT_MS -> Source.MAIN
        else -> Source.NONE
    }

    /** The phone drew for another size (or for none) than the tile now has. */
    fun needsReconnect(mapForTile: Boolean, declared: ClusterGeometry.Layout?, wanted: ClusterGeometry.Layout): Boolean =
        mapForTile && declared != wanted

    /** How long a reconnection for a size still has to wait after the previous one; 0 when it may go. */
    fun reconnectDelay(nowMs: Long, lastReconnectMs: Long): Long =
        if (lastReconnectMs <= 0L) 0L else (lastReconnectMs + RECONNECT_MIN_INTERVAL_MS - nowMs).coerceAtLeast(0L)

    fun holdShowing(nowMs: Long, holdUntilMs: Long): Boolean = nowMs < holdUntilMs
}
