package com.andrerinas.openheadunit.aap

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.Surface
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Lets any app lend MG4Link a surface for an Android Auto picture: a map tile on a home screen
 * (#82), whatever its signing key (#107). An app declares [PERMISSION] for MG4Link's settings to
 * offer the tile; binding needs no permission, so an app installed before MG4Link works too.
 *
 * The contract, agreed with MG4 Dash:
 * - The app sends the exact size of its surface, in pixels, and shows the surface as it is: no
 *   scaling, no cropping on its side.
 * - With the extra map on and shown in the app's tile (#77), MG4Link has the phone draw the map at
 *   exactly that size and copies it pixel for pixel: never cut, never stretched. The phone reads the
 *   size when it connects, so a new size takes one reconnection, a few seconds after it settles
 *   (at most [ProjectionTilePolicy.RECONNECT_MAX_IN_WINDOW] in [ProjectionTilePolicy.RECONNECT_WINDOW_MS]);
 *   until then the picture of the previous size is fitted whole into the new surface, with one
 *   scale for both axes.
 * - The tile never shows the main Android Auto picture: it has another shape and came cut
 *   (MG4Dash #164). Without the map, nothing is drawn and MG4Link says why ([reason]).
 *
 * Plain binder calls, no AIDL, on [DESCRIPTOR]:
 * - [TX_ATTACH] (synchronous, returns at once, never waits for the phone): an int 1 then the
 *   Surface (Surface.writeToParcel), then a client binder, then the surface's width and height in
 *   pixels. Replies with an int: 1 when a live picture goes on the surface right away (the map's
 *   last frame, even fitted from another size), else 0 and [CB_STATE] follows; then the reason
 *   int ([REASON_NONE] and the others). A size that changes, even without a new surface, is a
 *   [TX_DETACH] then a new [TX_ATTACH].
 * - [CB_STATE] on the client binder (one-way): showing 0/1, then the width and height of the
 *   picture drawn, then the reason (0 when showing). Showing 1 as long as a picture is on the
 *   surface, including the previous size's during a size change; 0 only when there is none. It is
 *   sent again when the reason changes while nothing shows. The client's death takes the surface back.
 * - [TX_DETACH] (synchronous, a few milliseconds): takes the surface back. Once it returns nothing
 *   renders on it any more: call it from SurfaceHolder.Callback.surfaceDestroyed, before returning.
 *   Only from the app holding the tile: another app's detach leaves it alone (#107).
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
                        reply?.writeInt(currentReason())
                        return true
                    }
                    attach(surface, client, Binder.getCallingUid())
                    reply?.writeInt(if (showing) 1 else 0)
                    reply?.writeInt(if (showing) REASON_NONE else currentReason().also { sentReason = it })
                }
                TX_DETACH -> {
                    // An app that lost the tile to another one and goes away must not cut its map.
                    if (ProjectionTilePolicy.mayDetach(Binder.getCallingUid(), holderUid)) detach("detached by the app")
                    else AppLog.i("ProjectionTile: detach ignored, another app holds the tile (#107)")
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

        /**
         * Whether another app can lend MG4Link a tile: any installed and enabled one that declares
         * [PERMISSION], MG4 Dash or another home screen, with no list of names (#107). Declared, not
         * granted: Android 9 does not grant a normal permission to an app installed before the one
         * that defines it, and binding needs none. From Android 11, only the apps MG4Link can see,
         * which those that bound it are.
         */
        fun lenderInstalled(packageManager: PackageManager, ownPackage: String): Boolean = try {
            @Suppress("DEPRECATION") // The flags object overload is API 33.
            packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).any { info ->
                info.packageName != ownPackage && info.applicationInfo?.enabled != false &&
                    info.requestedPermissions?.contains(PERMISSION) == true
            }
        } catch (_: Exception) { false }

        /** Why no map shows (MG4Dash #164): none in particular (no phone, map on its way). */
        const val REASON_NONE = 0
        /** The extra map is on, but for the instrument cluster. */
        const val REASON_MAP_ON_CLUSTER = 1
        /** The extra map is off. */
        const val REASON_MAP_OFF = 2
        /** The map was declared for the tile and the phone sent no picture in [ProjectionTilePolicy.MAP_WAIT_MS]. */
        const val REASON_NO_MAP = 3

        private val lock = Any()
        private var client: IBinder? = null
        /** The uid of the app holding the tile, the only one that may give it back (#107). */
        @Volatile private var holderUid: Int? = null
        private var deathRecipient: IBinder.DeathRecipient? = null
        @Volatile private var showing = false
        /** The size the attached tile gave in its ATTACH; 0 x 0 when it gave none. */
        @Volatile private var attachedSize = 0 to 0
        /** What the tile shows now. */
        @Volatile private var source = ProjectionTilePolicy.Source.NONE
        /** Until when a stopped map leaves the tile marked as showing: our own reconnection brings it back. */
        @Volatile private var holdUntilMs = 0L
        /** When the recent reconnections for a size happened, on the main thread only. */
        private val sizeReconnects = ArrayDeque<Long>()
        /** The reason last sent with showing 0, to send it again only when it changes. */
        @Volatile private var sentReason = REASON_NONE

        /** Why no map shows now, from the settings in force (the connected phone's own, #90). */
        private fun currentReason(): Int {
            val settings = settings() ?: return REASON_NONE
            return ProjectionTilePolicy.reason(settings.extraMap, settings.mapTarget == Settings.MAP_TARGET_DASH,
                ClusterVideo.active, ClusterVideo.ranThisSession, ClusterSinkProbe.declaredAgoMs(SystemClock.elapsedRealtime()))
        }

        /** Nothing shows and the reason changed: the app is told. */
        private fun tellReason() {
            if (showing || synchronized(lock) { client } == null) return
            if (currentReason() != sentReason) notify(false, 0, 0)
        }

        /** The extra map switched on or off, or sent elsewhere, in MG4Link's settings. */
        private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "extra-map" || key == "map-target" || key == Settings.KEY_PHONE_PROFILES) handler.post { routeTile() }
        }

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
                val wait = ProjectionTilePolicy.reconnectDelay(now, sizeReconnects)
                if (wait > 0) {
                    handler.postDelayed(this, wait)
                    return
                }
                sizeReconnects.addLast(now)
                while (sizeReconnects.size > ProjectionTilePolicy.RECONNECT_MAX_IN_WINDOW) sizeReconnects.removeFirst()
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
            if (showing && !ClusterVideo.active) notify(false, 0, 0)
        }

        private val routeAgain = Runnable { routeTile() }


        /**
         * Gives the tile the cluster map, or nothing, and tells the app why when nothing shows. True
         * when the map's last picture goes on the tile right away.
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
            // The main picture never goes on the tile any more.
            decoder?.setTile(null)
            val drawn = when (wanted) {
                ProjectionTilePolicy.Source.MAP -> ClusterVideo.setTile(tile)
                ProjectionTilePolicy.Source.NONE -> {
                    if (mapTarget) ClusterVideo.setTile(null)
                    false
                }
            }
            tellReason()
            return drawn
        }

        init {
            App.instance?.getSharedPreferences(Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                ?.registerOnSharedPreferenceChangeListener(settingsListener)
            // The session ended: a reason tied to it goes.
            ClusterSinkProbe.onEnded = { handler.post { routeTile() } }
            ClusterVideo.listener = { on -> if (on) onMapShowing() else onMapStopped() }
            ClusterVideo.onRunning = { routeTile() }
            // A new session: the map is coming, the tile waits for it; if none came in time, the app
            // is told the phone sends none.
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

        private fun attach(surface: Surface, newClient: IBinder?, uid: Int) {
            val decoder = decoder() ?: return
            synchronized(lock) {
                unlink()
                client = newClient
                holderUid = uid
                deathRecipient = newClient?.let { binder ->
                    IBinder.DeathRecipient { detach("the app holding the tile died") }.also {
                        runCatching { binder.linkToDeath(it, 0) }
                    }
                }
            }
            // Nothing is drawn on a surface just lent.
            showing = false
            decoder.tileListener = null
            AppLog.i("ProjectionTile: surface lent by another app (#82)")
            synchronized(lock) { this.surface = surface }
            // The map's last picture is drawn on the new surface at once: the reply says so, and
            // the app's placeholder never shows between a detach and an attach.
            if (routeTile()) showing = true
        }

        private fun detach(why: String) {
            val decoder = decoder()
            synchronized(lock) { unlink(); client = null; surface = null; holderUid = null }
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
                val reason = if (on) REASON_NONE else currentReason()
                data.writeInt(reason)
                if (!on) sentReason = reason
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
    enum class Source { MAP, NONE }

    /** A session that declared the cluster display gets this long to start its stream. */
    const val MAP_WAIT_MS = 8_000L
    /** A new tile size must hold this long before the phone is made to connect again. */
    const val RECONNECT_SETTLE_MS = 2_000L
    /** At most one reconnection for a size in this time: each one cuts the sound for a moment. */
    const val RECONNECT_MIN_INTERVAL_MS = 20_000L
    /**
     * And at most this many in [RECONNECT_WINDOW_MS]: an app that keeps sending new sizes cannot cut
     * the sound every [RECONNECT_MIN_INTERVAL_MS] (#107). Meanwhile the picture is fitted whole.
     */
    const val RECONNECT_MAX_IN_WINDOW = 3
    const val RECONNECT_WINDOW_MS = 10 * 60_000L
    /** How long the tile stays marked as showing while our own reconnection brings the map back. */
    const val HOLD_MS = 15_000L

    /**
     * [mapForTile]: the extra map is on and meant for the tile. Then the tile shows the map as soon
     * as its stream runs; otherwise nothing, never the main picture, which has another shape and
     * came cut (MG4Dash #164).
     */
    fun source(mapForTile: Boolean, mapRunning: Boolean, mapRanThisSession: Boolean, declaredAgoMs: Long?): Source =
        if (mapForTile && mapRunning) Source.MAP else Source.NONE

    /**
     * Why the tile has no map, for the app to say (MG4Dash #164): the map off, the map meant for the
     * cluster, or declared for the tile without a picture after [MAP_WAIT_MS]. [ProjectionTileService.REASON_NONE]
     * while the map runs or is on its way, and with no session.
     */
    fun reason(extraMap: Boolean, forTile: Boolean, mapRunning: Boolean, mapRanThisSession: Boolean, declaredAgoMs: Long?): Int = when {
        mapRunning -> ProjectionTileService.REASON_NONE
        !extraMap -> ProjectionTileService.REASON_MAP_OFF
        !forTile -> ProjectionTileService.REASON_MAP_ON_CLUSTER
        !mapRanThisSession && declaredAgoMs != null && declaredAgoMs >= MAP_WAIT_MS -> ProjectionTileService.REASON_NO_MAP
        else -> ProjectionTileService.REASON_NONE
    }

    /** The phone drew for another size (or for none) than the tile now has. */
    fun needsReconnect(mapForTile: Boolean, declared: ClusterGeometry.Layout?, wanted: ClusterGeometry.Layout): Boolean =
        mapForTile && declared != wanted

    /**
     * How long a reconnection for a size still has to wait, after the [recentMs] ones (oldest first):
     * [RECONNECT_MIN_INTERVAL_MS] after the last, and [RECONNECT_WINDOW_MS] after the one
     * [RECONNECT_MAX_IN_WINDOW] back; 0 when it may go.
     */
    fun reconnectDelay(nowMs: Long, recentMs: Collection<Long>): Long {
        val last = recentMs.lastOrNull() ?: return 0L
        val spacing = last + RECONNECT_MIN_INTERVAL_MS - nowMs
        val window = if (recentMs.size < RECONNECT_MAX_IN_WINDOW) 0L
            else recentMs.elementAt(recentMs.size - RECONNECT_MAX_IN_WINDOW) + RECONNECT_WINDOW_MS - nowMs
        return maxOf(spacing, window, 0L)
    }

    /** Only the app holding the tile gives it back; with none, a detach changes nothing anyway. */
    fun mayDetach(callerUid: Int, holderUid: Int?): Boolean = holderUid == null || callerUid == holderUid

    fun holdShowing(nowMs: Long, holdUntilMs: Long): Boolean = nowMs < holdUntilMs
}
