package com.mg4play.carplay.hud

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.mg4play.carplay.settings.Mg4PlaySettings

/**
 * Lets an external home screen (such as MG4Dash) lend MG4Play a [Surface] for CarPlay's
 * secondary-map stream (`stream 111`), matching MG4Link's raw Binder protocol byte-for-byte on
 * package `com.allgo.carplay.service`.
 *
 * Binding requires no permission so install order and signing keys never block MG4Dash.
 *
 * Wire contract on [DESCRIPTOR]:
 * - [TX_ATTACH] (1, synchronous): `int(1) + Surface` (or `int(0)`), `IBinder` client, optional
 *   `int width + int height`. Raw reply (no `writeNoException()`): `int(shownNow 0/1)`, `int(reason)`.
 * - [TX_DETACH] (2, synchronous): detaches only if `Binder.getCallingUid() == holderUid` (or no
 *   holder). Synchronously completes `clearOutput()` BEFORE returning so nothing draws after
 *   `SurfaceHolder.Callback.surfaceDestroyed`. Raw reply: `int(0)`.
 * - [CB_STATE] (1, `FLAG_ONEWAY` on client with [CLIENT_DESCRIPTOR]): `int(showing 0/1)`,
 *   `int(width)`, `int(height)`, `int(reason)`.
 *
 * Lock hierarchy: [routeLock] is strictly outside [stateLock] and outside
 * [CarPlayClusterStreamRouter]'s locks. [onBlitFrameState] (called from the EGL thread) only
 * acquires [stateLock], so it can never deadlock with synchronous `detach()` / `clearOutput()`.
 */
class CarPlayProjectionTileService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureContext(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder {
        ensureContext(applicationContext)
        return binder
    }

    override fun onDestroy() {
        detach("service destroyed")
        super.onDestroy()
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TX_ATTACH && code != TX_DETACH) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                TX_ATTACH -> {
                    val surface = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                    val client = data.readStrongBinder()
                    val size = if (data.dataAvail() >= 8) data.readInt() to data.readInt() else 0 to 0
                    if (surface == null || !surface.isValid) {
                        surface?.let { runCatching { it.release() } }
                        reply?.writeInt(0)
                        reply?.writeInt(currentReason())
                        return true
                    }
                    val (shownNow, replyReason) = attach(
                        surface = surface,
                        newClient = client,
                        uid = Binder.getCallingUid(),
                        width = size.first,
                        height = size.second,
                    )
                    reply?.writeInt(if (shownNow) 1 else 0)
                    reply?.writeInt(replyReason)
                }
                TX_DETACH -> {
                    if (!detach("detached by the app", callerUid = Binder.getCallingUid())) {
                        Log.i(TAG, "Tile detach ignored: another app holds the tile")
                    }
                    reply?.writeInt(0)
                }
            }
            return true
        }
    }

    companion object {
        private const val TAG = "MG4PlayTileService"

        const val ACTION = "com.allgo.carplay.service.PROJECTION_TILE"
        const val DESCRIPTOR = "com.allgo.carplay.service.IProjectionTile"
        const val CLIENT_DESCRIPTOR = "com.allgo.carplay.service.IProjectionTileClient"
        const val TX_ATTACH = IBinder.FIRST_CALL_TRANSACTION
        const val TX_DETACH = IBinder.FIRST_CALL_TRANSACTION + 1
        const val CB_STATE = IBinder.FIRST_CALL_TRANSACTION

        const val PERMISSION_ANDROID_AUTO = "com.allgo.app.androidauto.permission.PROJECTION_TILE"
        const val PERMISSION_CARPLAY = "com.allgo.carplay.service.permission.PROJECTION_TILE"

        /** No particular reason (no session, or map running / on its way). */
        const val REASON_NONE = 0

        /** Extra map is ON, but target is the instrument cluster. */
        const val REASON_MAP_ON_CLUSTER = 1

        /** Extra map is OFF. */
        const val REASON_MAP_OFF = 2

        /** Map was declared for the tile, but the phone sent no picture within 8,000 ms. */
        const val REASON_NO_MAP = 3

        /**
         * Returns `true` if any enabled external package declares either MG4Link's existing
         * `PROJECTION_TILE` permission (already declared by MG4Dash) or CarPlay's equivalent.
         */
        fun lenderInstalled(packageManager: PackageManager, ownPackage: String): Boolean = try {
            @Suppress("DEPRECATION") // The PackageInfoFlags overload is API 33.
            packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).any { info ->
                info.packageName != ownPackage &&
                    info.applicationInfo?.enabled != false &&
                    info.requestedPermissions?.any {
                        it == PERMISSION_ANDROID_AUTO || it == PERMISSION_CARPLAY
                    } == true
            }
        } catch (_: Exception) {
            false
        }

        private val routeLock = Any()
        private val stateLock = Any()
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile private var appContext: Context? = null
        @Volatile private var settingsOverride: Mg4PlaySettings? = null
        @Volatile private var router: CarPlayClusterStreamRouter? = null
        @Volatile private var nowMsProvider: () -> Long = { SystemClock.elapsedRealtime() }

        @Volatile private var sessionDeclaredForTile: Boolean = false
        @Volatile private var sessionDeclaredAtMs: Long? = null
        @Volatile private var declaredWidth: Int = 0
        @Volatile private var declaredHeight: Int = 0
        @Volatile private var streamRanThisSession: Boolean = false
        @Volatile private var streamActive: Boolean = false

        private var client: IBinder? = null
        private var surface: Surface? = null
        private var routedSurface: Surface? = null
        private var deathRecipient: IBinder.DeathRecipient? = null

        @Volatile private var holderUid: Int? = null
        @Volatile private var attachedSize: Pair<Int, Int> = 0 to 0
        @Volatile private var showing: Boolean = false
        @Volatile private var source: CarPlayProjectionTilePolicy.Source = CarPlayProjectionTilePolicy.Source.NONE
        @Volatile private var sentReason: Int = REASON_NONE

        val hasAttachedClient: Boolean
            get() = synchronized(stateLock) { surface != null }

        private val noMapCheck = Runnable { tellReason() }

        private fun ensureContext(context: Context) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
        }

        private fun settings(): Mg4PlaySettings? =
            settingsOverride ?: appContext?.let { Mg4PlaySettings(it) }

        /** Wires the active controller's settings and unified stream-111 router into this service. */
        fun attachController(
            context: Context,
            settings: Mg4PlaySettings,
            streamRouter: CarPlayClusterStreamRouter,
        ) {
            appContext = context.applicationContext
            settingsOverride = settings
            router = streamRouter
            streamActive = streamRouter.isStreamActive
            routeTile()
        }

        /** Detaches the controller's router on stop without dropping any bound launcher tile. */
        fun detachController(streamRouter: CarPlayClusterStreamRouter) {
            synchronized(routeLock) {
                if (router !== streamRouter) return
                synchronized(stateLock) {
                    routedSurface = null
                    source = CarPlayProjectionTilePolicy.Source.NONE
                }
                router = null
                streamActive = false
            }
            routeTile()
        }

        /** Called when a new AirPlay session builds its display configuration. */
        fun onSessionDeclared(forTile: Boolean, width: Int, height: Int) {
            sessionDeclaredForTile = forTile
            declaredWidth = if (forTile) width else 0
            declaredHeight = if (forTile) height else 0
            sessionDeclaredAtMs = if (forTile) nowMsProvider() else null
            streamRanThisSession = false
            mainHandler.removeCallbacks(noMapCheck)
            if (forTile) {
                mainHandler.postDelayed(noMapCheck, CarPlayProjectionTilePolicy.MAP_WAIT_MS + 200L)
            }
            routeTile()
        }

        /**
         * Called once AirPlay `RECORD` completes so slow MFi/TLS handshakes never eat into the
         * 8,000 ms [REASON_NO_MAP] wait window.
         */
        fun onSessionActive() {
            if (!sessionDeclaredForTile || streamRanThisSession) return
            sessionDeclaredAtMs = nowMsProvider()
            mainHandler.removeCallbacks(noMapCheck)
            mainHandler.postDelayed(noMapCheck, CarPlayProjectionTilePolicy.MAP_WAIT_MS + 200L)
            tellReason()
        }

        /** Called when the AirPlay session ends or is torn down. */
        fun onSessionEnded() {
            sessionDeclaredForTile = false
            declaredWidth = 0
            declaredHeight = 0
            sessionDeclaredAtMs = null
            streamRanThisSession = false
            streamActive = false
            mainHandler.removeCallbacks(noMapCheck)
            routeTile()
        }

        /** Called when relevant MG4Play settings (extra map, target, or reset) change. */
        fun onSettingsChanged() {
            val (w, h) = attachedSize
            if (w > 0 && h > 0) {
                settings()?.setTileSize(w, h)
            }
            routeTile()
        }

        /** Called by [CarPlayClusterStreamRouter] whenever stream 111 starts or stops. */
        fun onStreamStateChanged(active: Boolean) {
            streamActive = active
            routeTile()
        }

        /**
         * Called from the EGL thread when [CarPlayClusterBlit] swaps its first frame onto the tile
         * surface, or from stream stop with `showingFrame = false`.
         *
         * Strictly acquires ONLY [stateLock] when `showingFrame == true` (never [routeLock]) so
         * the EGL thread can never deadlock with synchronous [detach] / `clearOutput()`.
         */
        fun onBlitFrameState(
            showingFrame: Boolean,
            width: Int,
            height: Int,
            shownSurface: Surface?,
        ) {
            if (showingFrame) {
                if (shownSurface == null) return
                val sent = synchronized(stateLock) {
                    if (
                        surface !== shownSurface ||
                        source != CarPlayProjectionTilePolicy.Source.MAP ||
                        !streamActive
                    ) {
                        return@synchronized false
                    }
                    streamRanThisSession = true
                    notifyLocked(on = true, width = width, height = height)
                }
                if (sent) {
                    mainHandler.removeCallbacks(noMapCheck)
                    Log.i(TAG, "Tile showing CarPlay map (${width}x$height)")
                }
            } else {
                mainHandler.post { routeTile() }
            }
        }

        private fun currentReason(): Int {
            val s = settings() ?: return REASON_NONE
            val declaredAt = sessionDeclaredAtMs
            val declaredAgo = if (declaredAt != null) (nowMsProvider() - declaredAt).coerceAtLeast(0L) else null
            val activeRouter = router
            val mapRunningForTile = source == CarPlayProjectionTilePolicy.Source.MAP &&
                streamActive &&
                (showing || (activeRouter?.hasFrame == true))
            return CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = s.clusterMapEnabled,
                forTile = s.mapTarget == Mg4PlaySettings.MapTarget.DASH,
                mapRunningForTile = mapRunningForTile,
                ranThisSession = streamRanThisSession,
                declaredForTile = sessionDeclaredForTile,
                declaredAgoMs = declaredAgo,
            )
        }

        private fun tellReason() {
            synchronized(stateLock) {
                if (showing || client == null) return
                val reason = currentReason()
                if (reason != sentReason) {
                    notifyLocked(on = false, width = 0, height = 0)
                }
            }
        }

        private fun routeTile(): Boolean = synchronized(routeLock) { routeTileLocked() }

        /** Must be called while holding [routeLock]. */
        private fun routeTileLocked(notifyReason: Boolean = true): Boolean {
            val s = settings()
            val extraMapEnabled = s?.clusterMapEnabled == true
            val forTile = s?.mapTarget == Mg4PlaySettings.MapTarget.DASH
            val activeRouter = router

            var prevRouted: Surface? = null
            var wasShowing = false
            val (tile, wanted) = synchronized(stateLock) {
                val t = surface
                wasShowing = showing
                prevRouted = routedSurface
                val w = if (t == null || activeRouter == null) {
                    CarPlayProjectionTilePolicy.Source.NONE
                } else {
                    CarPlayProjectionTilePolicy.source(
                        extraMapEnabled = extraMapEnabled,
                        forTile = forTile,
                        declaredForTile = sessionDeclaredForTile,
                        streamActive = streamActive,
                    )
                }
                if (w != source) {
                    Log.i(TAG, "Tile route -> ${w.name.lowercase()}")
                }
                source = w
                routedSurface = if (w == CarPlayProjectionTilePolicy.Source.MAP) t else null
                t to w
            }

            val drawn = when (wanted) {
                CarPlayProjectionTilePolicy.Source.MAP -> {
                    val targetSurface = tile
                    if (targetSurface != null && activeRouter != null) {
                        if (
                            prevRouted === targetSurface &&
                            activeRouter.isAttached(CarPlayClusterStreamRouter.OutputOwner.TILE, targetSurface)
                        ) {
                            showing && activeRouter.hasFrame
                        } else {
                            val ok = activeRouter.attachOutput(CarPlayClusterStreamRouter.OutputOwner.TILE, targetSurface)
                            if (!activeRouter.isAttached(CarPlayClusterStreamRouter.OutputOwner.TILE, targetSurface)) {
                                synchronized(stateLock) {
                                    if (routedSurface === targetSurface) {
                                        routedSurface = null
                                        source = CarPlayProjectionTilePolicy.Source.NONE
                                    }
                                }
                                if (wasShowing) {
                                    notify(on = false, width = 0, height = 0)
                                }
                                false
                            } else {
                                ok
                            }
                        }
                    } else {
                        false
                    }
                }
                CarPlayProjectionTilePolicy.Source.NONE -> {
                    val toClear = prevRouted
                    if (toClear != null) {
                        activeRouter?.detachOutput(CarPlayClusterStreamRouter.OutputOwner.TILE, toClear)
                    }
                    if (wasShowing) {
                        notify(on = false, width = 0, height = 0)
                    }
                    false
                }
            }
            if (drawn) {
                streamRanThisSession = true
                mainHandler.removeCallbacks(noMapCheck)
            }
            if (notifyReason && !drawn) tellReason()
            return drawn
        }

        private fun attach(
            surface: Surface,
            newClient: IBinder?,
            uid: Int,
            width: Int,
            height: Int,
        ): Pair<Boolean, Int> = synchronized(routeLock) {
            val recipient = newClient?.let { binder ->
                IBinder.DeathRecipient {
                    detach("the app holding the tile died", expectedClient = binder)
                }
            }
            if (newClient != null && recipient != null) {
                try {
                    newClient.linkToDeath(recipient, 0)
                } catch (_: RemoteException) {
                    runCatching { surface.release() }
                    return@synchronized false to currentReason()
                }
            }

            var replacedSurface: Surface? = null
            var replacedRouted: Surface? = null
            synchronized(stateLock) {
                unlinkLocked()
                replacedSurface = this.surface?.takeIf { it !== surface }
                replacedRouted = routedSurface?.takeIf { it !== surface }
                if (replacedRouted != null) {
                    routedSurface = null
                }
                client = newClient
                holderUid = uid
                deathRecipient = recipient
                this.surface = surface
                attachedSize = width to height
                showing = false
            }
            if (replacedRouted != null) {
                router?.detachOutput(CarPlayClusterStreamRouter.OutputOwner.TILE, replacedRouted)
            }
            if (replacedSurface != null) {
                runCatching { replacedSurface!!.release() }
            }
            if (width > 0 && height > 0) {
                settings()?.setTileSize(width, height)
            }
            Log.i(TAG, "Tile surface attached (uid=$uid, size=${width}x$height)")

            val drawn = routeTileLocked(notifyReason = false)
            val attached = router?.isAttached(CarPlayClusterStreamRouter.OutputOwner.TILE, surface) == true
            synchronized(stateLock) {
                if (
                    (showing || (drawn && streamActive && attached)) &&
                    this.surface === surface &&
                    client === newClient
                ) {
                    showing = true
                    streamRanThisSession = true
                    sentReason = REASON_NONE
                    true to REASON_NONE
                } else {
                    if (source == CarPlayProjectionTilePolicy.Source.MAP && (!streamActive || !attached)) {
                        source = CarPlayProjectionTilePolicy.Source.NONE
                        routedSurface = null
                    }
                    val reason = currentReason()
                    sentReason = reason
                    false to reason
                }
            }
        }

        private fun detach(
            why: String,
            callerUid: Int? = null,
            expectedClient: IBinder? = null,
        ): Boolean = synchronized(routeLock) {
            var oldSurface: Surface? = null
            var oldRouted: Surface? = null
            val allowed = synchronized(stateLock) {
                if (callerUid != null && !CarPlayProjectionTilePolicy.mayDetach(callerUid, holderUid)) {
                    return@synchronized false
                }
                if (expectedClient != null && client !== expectedClient) {
                    return@synchronized false
                }
                oldSurface = surface
                oldRouted = routedSurface
                unlinkLocked()
                client = null
                surface = null
                routedSurface = null
                holderUid = null
                attachedSize = 0 to 0
                source = CarPlayProjectionTilePolicy.Source.NONE
                showing = false
                true
            }
            if (!allowed) return@synchronized false
            val toClear = oldRouted ?: oldSurface
            if (toClear != null) {
                router?.detachOutput(CarPlayClusterStreamRouter.OutputOwner.TILE, toClear)
            }
            oldSurface?.let { runCatching { it.release() } }
            Log.i(TAG, "Tile surface detached ($why)")
            true
        }

        private fun unlinkLocked() {
            val c = client ?: return
            deathRecipient?.let { runCatching { c.unlinkToDeath(it, 0) } }
            deathRecipient = null
        }

        private fun notify(on: Boolean, width: Int, height: Int): Boolean = synchronized(stateLock) {
            notifyLocked(on, width, height)
        }

        /** Must be called while holding [stateLock]. */
        private fun notifyLocked(on: Boolean, width: Int, height: Int): Boolean {
            val activeClient = client
            if (activeClient == null) {
                showing = false
                return false
            }
            showing = on
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(CLIENT_DESCRIPTOR)
                data.writeInt(if (on) 1 else 0)
                data.writeInt(width)
                data.writeInt(height)
                val reason = if (on) REASON_NONE else currentReason()
                data.writeInt(reason)
                sentReason = reason
                activeClient.transact(CB_STATE, data, null, IBinder.FLAG_ONEWAY)
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Could not notify tile client: ${e.message}")
                return false
            } finally {
                data.recycle()
            }
        }

        internal fun setClockForTests(provider: () -> Long) {
            nowMsProvider = provider
        }

        internal fun fireNoMapCheckForTests() {
            noMapCheck.run()
        }

        internal fun resetForTests() {
            mainHandler.removeCallbacks(noMapCheck)
            detach("test reset")
            synchronized(routeLock) {
                synchronized(stateLock) {
                    appContext = null
                    settingsOverride = null
                    router = null
                    nowMsProvider = { SystemClock.elapsedRealtime() }
                    sessionDeclaredForTile = false
                    sessionDeclaredAtMs = null
                    declaredWidth = 0
                    declaredHeight = 0
                    streamRanThisSession = false
                    streamActive = false
                    sentReason = REASON_NONE
                    attachedSize = 0 to 0
                }
            }
        }
    }
}

/** Pure-JVM decisions for CarPlay's lent home-screen map tile. */
internal object CarPlayProjectionTilePolicy {
    enum class Source { MAP, NONE }

    /** A session that declared the tile display gets this long to send its first picture. */
    const val MAP_WAIT_MS = 8_000L

    /**
     * Routes stream 111 to the lent tile only when extra map is enabled for the tile, the active
     * session declared a tile display, and stream 111 is currently active. Never shows main video.
     */
    fun source(
        extraMapEnabled: Boolean,
        forTile: Boolean,
        declaredForTile: Boolean,
        streamActive: Boolean,
    ): Source = if (extraMapEnabled && forTile && declaredForTile && streamActive) {
        Source.MAP
    } else {
        Source.NONE
    }

    /**
     * Wire reason reported to the launcher when nothing shows on the tile:
     * - [CarPlayProjectionTileService.REASON_MAP_OFF] (2) when extra map is OFF.
     * - [CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER] (1) when target is instrument cluster.
     * - [CarPlayProjectionTileService.REASON_NO_MAP] (3) when declared for the tile and no picture
     *   arrived within [MAP_WAIT_MS].
     * - [CarPlayProjectionTileService.REASON_NONE] (0) otherwise (idle, running, or on its way).
     */
    fun reason(
        extraMapEnabled: Boolean,
        forTile: Boolean,
        mapRunningForTile: Boolean,
        ranThisSession: Boolean,
        declaredForTile: Boolean,
        declaredAgoMs: Long?,
    ): Int = when {
        !extraMapEnabled -> CarPlayProjectionTileService.REASON_MAP_OFF
        !forTile -> CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER
        mapRunningForTile -> CarPlayProjectionTileService.REASON_NONE
        declaredForTile && !ranThisSession && declaredAgoMs != null && declaredAgoMs >= MAP_WAIT_MS ->
            CarPlayProjectionTileService.REASON_NO_MAP
        else -> CarPlayProjectionTileService.REASON_NONE
    }

    /** Only the app holding the tile may detach it; with no holder, detach changes nothing. */
    fun mayDetach(callerUid: Int, holderUid: Int?): Boolean =
        holderUid == null || callerUid == holderUid
}
