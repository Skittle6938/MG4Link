package com.mg4play.carplay.session

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.view.MotionEvent
import android.view.Surface
import androidx.core.content.ContextCompat
import com.allgo.carplay.service.CarPlayActivity
import com.allgo.carplay.service.CarPlayControllerHooks
import com.allgo.carplay.service.CarPlayRuiBridge
import com.allgo.carplay.service.CarPlayService
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.evsuite.hardware.saic.SaicMediaPlayer
import com.mg4play.carplay.AllgoCarPlayMediaBridge
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.Mg4PlaySessionState
import com.mg4play.carplay.hud.CarPlayClusterMapOverlay
import com.mg4play.carplay.hud.CarPlayClusterMediaOverlay
import com.mg4play.carplay.hud.CarPlayClusterPolicy
import com.mg4play.carplay.hud.CarPlayClusterPollHub
import com.mg4play.carplay.hud.CarPlayClusterStreamRouter
import com.mg4play.carplay.hud.CarPlayProjectionTileService
import com.mg4play.carplay.logging.Mg4PlayLog
import com.mg4play.carplay.media.CarPlayTouchMapper
import com.mg4play.carplay.media.Mg4CarPlayMediaSink
import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.mfi.MfiSelfCheckResult
import com.mg4play.carplay.mfi.Mg4MfiSocketAuthenticator
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayDeviceInfo
import com.mg4play.carplay.protocol.airplay.AirPlayDisplayConfig
import com.mg4play.carplay.protocol.airplay.AirPlaySession
import com.mg4play.carplay.protocol.airplay.AirPlaySessionListener
import com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay
import com.mg4play.carplay.protocol.airplay.CarPlayMediaButton
import com.mg4play.carplay.protocol.airplay.CarPlayMediaEngine
import com.mg4play.carplay.protocol.iap2.filetransfer.Iap2FileTransferReceiver
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame
import com.mg4play.carplay.protocol.network.CarHotspotStatus
import com.mg4play.carplay.protocol.network.CarPlayBonjour
import com.mg4play.carplay.protocol.network.diagnosticSummary
import com.mg4play.carplay.protocol.transport.BlockingDuplexByteStream
import com.mg4play.carplay.protocol.transport.BluetoothRfcommDuplexStream
import com.mg4play.carplay.protocol.transport.DevIpodOutDuplexStream
import com.mg4play.carplay.protocol.transport.EvChargingConnectors
import com.mg4play.carplay.protocol.transport.Iap2IdentificationConfig
import com.mg4play.carplay.protocol.transport.Iap2MfiAuthenticationClient
import com.mg4play.carplay.protocol.transport.Iap2WiredCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WiredControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WirelessControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessIdentification
import com.mg4play.carplay.settings.Mg4PlaySettings
import com.mg4play.carplay.ui.Mg4PlaySettingsActivity
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Live read-only state observed by [CarPlayActivity] for overlay visibility and diagnostics. */
data class Mg4PlayUiState(
    val running: Boolean = false,
    val phase: String = ProjectionCoexistenceContract.PHASE_IDLE,
    val wireless: Boolean = true,
    val videoActive: Boolean = false,
    val airPlayPort: Int = AirPlayConfig.DEFAULT_AIRPLAY_PORT,
    val networkSummary: String = "",
    val statusDetail: String = "",
    val mfiResult: MfiSelfCheckResult? = null,
    val androidAutoActive: Boolean = false,
)

/**
 * Main MG4Play CarPlay orchestrator.
 *
 * Coordinates:
 * - Dual-stack AirPlay server (`::` on port `7001`, bypassing MG4's port `7000` firewall drop)
 * - Per-interface Bonjour advertisement (`_airplay._tcp` / `_carplay-ctrl._tcp`) on MG4 SoftAP
 *   (IPv4 on SWI68/69/131, IPv6 link-local on SWI132/133) and wired native `usb0` IPv6
 * - Wireless Bluetooth insecure RFCOMM iAP2 bootstrap to paired Apple devices
 * - Hardware Apple MFi 3.0 authentication (`/dev/socket/MFISocket`)
 * - MG4-native MediaTek low-latency video decoder & SAIC DSP audio sink (`50`/`52`/`53`/Siri)
 * - MG4 EV battery/range telemetry (`0xA101`) & Now Playing metadata (`0x5001` → `RemoteUIMediaBrowserService`)
 * - Symmetric coexistence lease with `MG4Link` (`com.allgo.app.androidauto`)
 */
class Mg4PlayController(
    context: Context,
    private val mfiProvider: () -> MfiAuthenticator?,
    private val mediaBridgeProvider: () -> AllgoCarPlayMediaBridge?,
    private val openActivity: () -> Unit,
    private val airPlayPort: Int = AirPlayConfig.DEFAULT_AIRPLAY_PORT,
) : CarPlayControllerHooks, AirPlaySessionListener {

    private val appContext = context.applicationContext
    private val settings = Mg4PlaySettings(appContext)
    private val identityStore = Mg4IdentityStore(appContext)
    private val identity = identityStore.loadOrCreateIdentity()
    private val pairingStore = identityStore.createPairingStore()
    private val evVehicleProvider = Mg4EvVehicleProvider()
    private val nowPlayingParser = Mg4NowPlayingParser()
    private val artworkStore = Mg4ArtworkStore()
    private val clusterMediaOverlay = CarPlayClusterMediaOverlay(
        context = appContext,
        enabled = { settings.clusterMediaEnabled },
    )
    private val clusterStreamRouter = CarPlayClusterStreamRouter(
        onConsumerVisible = { visible ->
            val session = activeSession.get() ?: return@CarPlayClusterStreamRouter
            runOnControl { session.setClusterUiShown(visible) }
        },
        onFrameStateChanged = { showing, width, height, surface ->
            CarPlayProjectionTileService.onBlitFrameState(showing, width, height, surface)
        },
        onStreamStateChanged = { active ->
            CarPlayProjectionTileService.onStreamStateChanged(active)
        },
    )
    private val clusterMapOverlay = CarPlayClusterMapOverlay(
        context = appContext,
        router = clusterStreamRouter,
        enabled = { settings.clusterMapEnabled && settings.mapTarget == Mg4PlaySettings.MapTarget.CLUSTER },
        edgeFadeEnabled = { settings.clusterEdgeFade },
    )

    private val lifecycleLock = Any()
    private val bonjourSyncLock = Any()
    private val sessionLock = Any()
    private val surfaceLock = Any()
    private val nowPlayingLock = Any()
    private val stationRestoreLock = Any()
    private val wiredStartLock = Any()
    private val wiredDeviceOpenLock = Any()
    private val wirelessStartLock = Any()
    private val stationRestoreGen = AtomicLong(0L)
    private val connectSessionGen = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val siriActive = AtomicBoolean(false)
    private val mediaPlaybackActive = AtomicBoolean(false)
    private val touchDisabled = AtomicBoolean(false)
    private val btReceiverRegistered = AtomicBoolean(false)
    private val wifiApReceiverRegistered = AtomicBoolean(false)
    private val cpDetachedReceiverRegistered = AtomicBoolean(false)
    private val hotspotOwnedByUs = AtomicBoolean(false)
    private val wiredIapGen = AtomicLong(0L)
    private val wiredIapActive = AtomicBoolean(false)
    private val wirelessRfcommGen = AtomicLong(0L)
    private val wirelessRfcommActive = AtomicBoolean(false)

    private val activeSession = AtomicReference<AirPlaySession?>(null)
    private val activeMediaSink = AtomicReference<Mg4CarPlayMediaSink?>(null)
    private val activeRfcommSocket = AtomicReference<BluetoothSocket?>(null)
    private val activeRfcommStream = AtomicReference<AutoCloseable?>(null)
    private val activeIapTunnelSession = AtomicReference<AutoCloseable?>(null)
    private val activeWiredIapStream = AtomicReference<AutoCloseable?>(null)
    private val activeWiredIapSession = AtomicReference<AutoCloseable?>(null)
    private val activeWiredControlClient = AtomicReference<Iap2WiredControlClient?>(null)
    private val currentSurface = AtomicReference<Surface?>(null)
    private val aclConnectedBtMacs = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var activeWiredNodePath: String? = null
    @Volatile private var surfaceWidth: Int = initialDisplaySize().first
    @Volatile private var surfaceHeight: Int = initialDisplaySize().second
    @Volatile private var carNightMode: Boolean = false
    @Volatile private var pendingPhoneName: String = ""
    @Volatile private var pendingPhoneBtMac: ByteArray? = null
    @Volatile private var wiredInterface: Mg4WiredInterface? = null
    @Volatile private var activeSessionWired: Boolean = false
    @Volatile private var wifiSnapshot: Mg4WifiEndpointSnapshot? = null
    @Volatile private var userConnectWindowUntilNs: Long = 0L
    @Volatile private var silentYieldUntilNs: Long = 0L
    @Volatile private var declaredClusterWidth: Int = 0
    @Volatile private var declaredClusterHeight: Int = 0
    @Volatile private var declaredForTile: Boolean = false

    internal data class BonjourTarget(
        val key: String,
        val host: String?,
        val ifaceName: String?,
    )

    internal data class BindDiff(
        val toRemove: List<String>,
        val toAdd: List<String>,
    )

    internal data class BtCandidateInfo(
        val address: String,
        val name: String?,
        val uuids: List<String>,
        val connected: Boolean,
    )

    internal data class BtCandidatePlan(
        val orderedAddresses: List<String>,
        val sdpFetchAddresses: List<String>,
    )

    private data class BoundAirPlayServer(
        val bindLabel: String,
        val server: ServerSocket,
        val acceptThread: Thread,
    )

    private val airPlayServers = LinkedHashMap<String, BoundAirPlayServer>()
    private var wiredMonitor: Mg4WiredUsbMonitor? = null
    private var mirroringBridge: Mg4MirroringControlBridge? = null
    private var stationRestoreFuture: ScheduledFuture<*>? = null
    private val bonjourEntries = LinkedHashMap<String, CarPlayBonjour>()
    private var desiredBonjourKeys: Set<String> = emptySet()

    private val controlExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-control").apply { isDaemon = true }
    }
    private val rfcommExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-rfcomm").apply { isDaemon = true }
    }
    private val wiredIapExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-wired-iap2").apply { isDaemon = true }
    }
    private val iapTunnelExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-iap-tunnel").apply { isDaemon = true }
    }
    private val teardownExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-teardown").apply { isDaemon = true }
    }
    private val bonjourCloseExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-bonjour-close").apply { isDaemon = true }
    }
    private val stationRestoreExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "mg4play-wifi-restore").apply { isDaemon = true }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val addr = runCatching { device.address?.trim()?.uppercase(Locale.ROOT) }.getOrNull()
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    if (!addr.isNullOrEmpty()) aclConnectedBtMacs.remove(addr)
                    return
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    if (!addr.isNullOrEmpty()) aclConnectedBtMacs.add(addr)
                }
                else -> return
            }
            if (!settings.wirelessEnabled || !settings.autoConnectOnBluetooth) return
            if (isWiredCarPlayActiveOrAttached()) {
                Mg4PlayLog.i(TAG, "Wired USB CarPlay active/attached; ignoring BT ACL wireless auto-connect")
                return
            }
            val name = safeDeviceName(device)
            val uuids = safeDeviceUuids(device)
            if (!ProjectionCoexistenceContract.isAppleBluetoothDevice(name, uuids)) {
                // Populate SDP UUIDs in the background for renamed iPhones with empty cached UUIDs,
                // never poking recognizable Android devices.
                if (uuids.isEmpty() && !isLikelyAndroidDevice(name, uuids) && hasBluetoothConnectPermission()) {
                    @SuppressLint("MissingPermission")
                    runCatching { device.fetchUuidsWithSdp() }
                }
                return
            }
            Mg4PlayLog.i(TAG, "Bonded Apple Bluetooth device connected; scheduling polite wireless CarPlay bootstrap")
            runOnControl {
                tryAutoConnectWireless(listOf(device), forceYieldAndroidAuto = false)
            }
        }
    }

    private val wifiApReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            if (intent.action != ACTION_WIFI_AP_STATE_CHANGED) return
            val state = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
            if (state == WIFI_AP_STATE_ENABLED || state == WIFI_AP_STATE_DISABLED) {
                Mg4PlayLog.i(TAG, "SoftAP state changed (state=$state); refreshing CarPlay network & Bonjour")
                runOnControl { refreshNetworkAndBonjour() }
            }
            if (state == WIFI_AP_STATE_DISABLED) {
                // Re-attempt restoring a paused wlan0 if MG4Play paused station while restarting a
                // pre-existing SoftAP (hotspotOwnedByUs == false) and the AP later went down.
                runCatching {
                    stationRestoreExecutor.execute {
                        if (
                            running.get() &&
                            activeSession.get() == null &&
                            !wirelessRfcommActive.get() &&
                            !isSilentYieldWindowActive() &&
                            !Mg4PlaySessionState.isAndroidAutoPeerActive(appContext) &&
                            Mg4SoftApManager.isEnabled(appContext) != true
                        ) {
                            runCatching { Mg4SoftApManager.restorePausedStation(appContext) }
                        }
                    }
                }
            }
        }
    }

    private val cpDetachedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            if (intent.action != ACTION_CP_DEVICE_DETACHED) return
            Mg4PlayLog.i(TAG, "Received CP_DEVICE_DETACHED broadcast; tearing down wired USB CarPlay")
            handleWiredDeviceDetached()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        activeController = this
        settings.syncCarPullDownGlobal()
        runCatching { SaicMediaPlayer.connectProjection(appContext) }
        CarPlayProjectionTileService.attachController(appContext, settings, clusterStreamRouter)
        Mg4PlaySettingsActivity.onSettingsApplied = ::onSettingsChanged
        SaicCarAudioSource.onCarPlayFocusChange = { change ->
            activeMediaSink.get()?.onAudioFocusChange(change)
            if (activeSession.get() != null) {
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> clusterMediaOverlay.onOtherAudioSource("audio focus loss")
                    AudioManager.AUDIOFOCUS_GAIN -> clusterMediaOverlay.onPlaybackStarted()
                }
            }
        }
        registerBluetoothReceiver()
        registerWifiApReceiver()
        registerCpDetachedReceiver()
        startAirPlayServer()
        startWiredUsbMonitor()
        startMirroringControlBridge()
        updateState {
            copy(
                running = true,
                airPlayPort = airPlayPort,
                androidAutoActive = Mg4PlaySessionState.isAndroidAutoPeerActive(appContext),
                statusDetail = "Listening on port $airPlayPort",
            )
        }
        runOnControl {
            runMfiSelfCheck()
            refreshNetworkAndBonjour()
            maybeAttachExistingWiredIphone()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (activeController === this) activeController = null
        if (Mg4PlaySettingsActivity.onSettingsApplied != null) {
            Mg4PlaySettingsActivity.onSettingsApplied = null
        }
        SaicCarAudioSource.onCarPlayFocusChange = null
        connectSessionGen.incrementAndGet()
        cancelPendingStationRestore()
        unregisterBluetoothReceiver()
        unregisterWifiApReceiver()
        unregisterCpDetachedReceiver()
        cancelWiredIap()
        cancelWirelessRfcommBootstrap()
        mirroringBridge?.stop()
        mirroringBridge = null
        wiredMonitor?.stop()
        wiredMonitor = null
        closeBonjourInstances(async = false)
        stopAirPlayServer()
        teardownActiveSession(publishIdle = true, scheduleRestore = false, closeWiredIap = true)
        val aaPeerActive = isSilentYieldWindowActive() || Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)
        if (!aaPeerActive) {
            if (hotspotOwnedByUs.compareAndSet(true, false)) {
                runCatching { Mg4SoftApManager.disable(appContext) }
            }
            runCatching { Mg4SoftApManager.restorePausedStation(appContext) }
        } else {
            hotspotOwnedByUs.set(false)
            Mg4PlayLog.i(TAG, "stop(): Android Auto peer active; preserving shared SoftAP and wlan0 state")
        }
        CarPlayProjectionTileService.detachController(clusterStreamRouter)
        clusterStreamRouter.stopStream()
        clusterMapOverlay.close()
        clusterMediaOverlay.close()
        synchronized(surfaceLock) {
            currentSurface.getAndSet(null)?.let { runCatching { it.release() } }
        }
        controlExecutor.shutdownNow()
        rfcommExecutor.shutdownNow()
        wiredIapExecutor.shutdownNow()
        iapTunnelExecutor.shutdownNow()
        teardownExecutor.shutdownNow()
        bonjourCloseExecutor.shutdownNow()
        stationRestoreExecutor.shutdownNow()
        updateState { Mg4PlayUiState(running = false) }
    }

    /** Triggered by `CarPlayActivity` button or `ICarPlayService.TX_START_SESSION`. */
    override fun requestConnect(forceYieldAndroidAuto: Boolean) {
        if (!running.get()) return
        if (forceYieldAndroidAuto) {
            userConnectWindowUntilNs = System.nanoTime() + USER_CONNECT_WINDOW_NS
            silentYieldUntilNs = 0L
        }
        val reqGen = connectSessionGen.incrementAndGet()
        Mg4PlayLog.i(TAG, "requestConnect(forceYieldAndroidAuto=$forceYieldAndroidAuto)")
        runOnControl {
            if (!running.get() || connectSessionGen.get() != reqGen) return@runOnControl
            clearBonjourSeenServices()
            val aaActive = Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)
            if (aaActive && !forceYieldAndroidAuto) {
                Mg4PlayLog.i(TAG, "Android Auto is active; skipping automatic CarPlay connect")
                updateState { copy(androidAutoActive = true, statusDetail = "Android Auto active") }
                return@runOnControl
            }
            if (aaActive && forceYieldAndroidAuto) {
                Mg4PlayLog.i(TAG, "Driver requested CarPlay: asking MG4Link to yield cleanly")
                updateState { copy(statusDetail = "Switching from Android Auto…") }
                Mg4PlaySessionState.requestAndroidAutoYield(appContext)
                waitForAndroidAutoRelease()
            }
            if (!running.get() || connectSessionGen.get() != reqGen) return@runOnControl
            if (activeSession.get() != null) {
                Mg4PlayLog.i(TAG, "requestConnect: session already active, requesting keyframe")
                activeMediaSink.get()?.requestKeyFrame()
                return@runOnControl
            }
            if (isWiredIapRunning()) {
                Mg4PlayLog.i(TAG, "requestConnect: wired USB iAP2 handshake already in progress")
                return@runOnControl
            }
            // If a wired iPhone is still physically attached (e.g. after onStopSession), reconnect
            // wired CarPlay directly without requiring a physical USB replug.
            if (isWiredIphonePhysicallyAttached()) {
                Mg4PlayLog.i(TAG, "requestConnect: wired iPhone still attached; reconnecting wired USB CarPlay")
                startWiredUsbIap2(DevIpodOutDuplexStream.DEFAULT_DEVICE_PATH, onlyIfIdle = true)
                return@runOnControl
            }
            if (!settings.wirelessEnabled) {
                Mg4PlayLog.i(TAG, "requestConnect: wireless disabled, waiting for USB on port $airPlayPort")
                updateState {
                    copy(
                        androidAutoActive = false,
                        statusDetail = "Wireless disabled · waiting for USB on port $airPlayPort",
                    )
                }
                return@runOnControl
            }
            // Publish PHASE_CONNECTING BEFORE ensureHotspotReadyAndRefresh() so MG4Link never races
            // SoftAP / wlan0 bring-up during the 15 s hotspot wait window.
            publishEarlyWirelessConnectingLease()
            ensureHotspotReadyAndRefresh(reqGen)
            if (!running.get() || connectSessionGen.get() != reqGen) {
                resetIdleIfNoAirPlaySession()
                return@runOnControl
            }
            if (isWiredCarPlayActiveOrAttached()) {
                Mg4PlayLog.i(TAG, "requestConnect: wired USB became active during hotspot prep; skipping wireless")
                resetIdleIfNoAirPlaySession()
                return@runOnControl
            }
            val candidates = findWirelessBluetoothCandidates(allowManualFallback = forceYieldAndroidAuto)
            if (candidates.isNotEmpty()) {
                Mg4PlayLog.i(
                    TAG,
                    "requestConnect: ${candidates.size} Apple/fallback BT candidate(s) found; launching wireless bootstrap",
                )
                tryAutoConnectWireless(
                    candidates = candidates,
                    forceYieldAndroidAuto = forceYieldAndroidAuto,
                    hotspotPrepared = true,
                    connectGen = reqGen,
                )
            } else {
                Mg4PlayLog.i(TAG, "requestConnect: no bonded Apple BT device found; waiting on port $airPlayPort")
                resetIdleIfNoAirPlaySession()
                updateState {
                    copy(
                        androidAutoActive = false,
                        statusDetail = "Waiting for iPhone on port $airPlayPort (Wi-Fi / USB)",
                    )
                }
            }
        }
    }

    // ── CarPlayControllerHooks ───────────────────────────────────────────────

    override fun onSurfaceChanged(surface: Surface?) {
        val previous = synchronized(surfaceLock) {
            val prev = currentSurface.getAndSet(surface)
            // Synchronous detach when surface == null guarantees MediaCodec stops rendering
            // before SurfaceHolder.surfaceDestroyed() returns.
            activeMediaSink.get()?.setSurface(surface)
            prev
        }
        if (previous != null && previous !== surface) {
            runCatching { previous.release() }
        }
        if (surface != null && activeSession.get() != null) {
            activeMediaSink.get()?.requestKeyFrame()
        }
    }

    override fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            surfaceWidth = width
            surfaceHeight = height
        }
    }

    override fun onTouchEvent(event: MotionEvent): Int {
        if (touchDisabled.get()) return 0
        val session = activeSession.get() ?: return 0
        val contacts = CarPlayTouchMapper.contacts(event, surfaceWidth, surfaceHeight)
        return if (session.sendTouch(contacts)) 1 else 0
    }

    override fun onKeyEvent(keyCode: Int, action: Int): Int {
        val session = activeSession.get() ?: return -1
        // Stock AllGo / com.allgo.rui / MG4Dash convention:
        // action == 0 -> release, action == 1 -> press, action == 2 -> full press+50ms+release tap.
        if (action != RUI_KEY_ACTION_PRESS && action != RUI_KEY_ACTION_TAP) return 0
        if (CarPlayMediaButton.opensSiri(keyCode)) {
            session.invokeSiri()
            return 1
        }
        CarPlayMediaButton.telephonyForKeyCode(keyCode)?.let { telephonyIndex ->
            session.sendTelephony(telephonyIndex)
            return 1
        }
        CarPlayMediaButton.forKeyCode(keyCode)?.let { mediaIndex ->
            session.sendMedia(mediaIndex)
            return 1
        }
        return 0
    }

    override fun onPauseCarPlay(pause: Boolean) {
        if (pause) CarPlayRuiBridge.setScreenShown(false)
    }

    override fun onResumeCarPlay() {
        CarPlayRuiBridge.setScreenShown(true)
        activeMediaSink.get()?.requestKeyFrame()
    }

    override fun onStopSession() {
        onStopSession(silentYield = false)
    }

    override fun onStopSession(silentYield: Boolean) {
        // Immediately release the coexistence lease BEFORE any teardown so MG4Link never waits,
        // bump generations and close blocking RFCOMM socket synchronously, and offload stream
        // close/join + decoder teardown to teardownExecutor off the Main/Binder thread.
        Mg4PlayLog.i(TAG, "onStopSession requested (silentYield=$silentYield)")
        userConnectWindowUntilNs = 0L
        if (silentYield) {
            silentYieldUntilNs = System.nanoTime() + SILENT_YIELD_WINDOW_NS
            cancelPendingStationRestore()
        }
        Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
        connectSessionGen.incrementAndGet()
        cancelWiredIap()
        cancelWirelessRfcommBootstrap(closeStream = false)
        updateState {
            copy(
                phase = ProjectionCoexistenceContract.PHASE_IDLE,
                videoActive = false,
                statusDetail = "Ready on port $airPlayPort",
            )
        }
        runCatching {
            teardownExecutor.execute {
                teardownActiveSession(publishIdle = true, scheduleRestore = false, closeWiredIap = true)
                val preserveSoftApForPeer = silentYield ||
                    isSilentYieldWindowActive() ||
                    Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)
                if (preserveSoftApForPeer) {
                    hotspotOwnedByUs.set(false)
                    Mg4PlayLog.i(TAG, "onStopSession(silentYield=$silentYield): preserving SoftAP for Android Auto handoff")
                } else {
                    // If MG4Play brought up the SoftAP, take it down so the iPhone leaves the AP
                    // cleanly instead of spinning in a reconnect loop, then restore any paused Wi-Fi.
                    if (hotspotOwnedByUs.compareAndSet(true, false)) {
                        runCatching { Mg4SoftApManager.disable(appContext) }
                    }
                    scheduleStationRestore()
                }
            }
        }
    }

    override fun onScreenFocusChanged(focus: Int) {
        if (focus != 0) {
            CarPlayRuiBridge.setScreenShown(true)
            activeMediaSink.get()?.requestKeyFrame()
        }
    }

    override fun onLaunchSiri(mode: Int): Int {
        val session = activeSession.get() ?: return -1
        val action = when (mode) {
            CarPlayService.SIRI_PREWARM -> 1
            CarPlayService.SIRI_BUTTON_DOWN -> 2
            CarPlayService.SIRI_BUTTON_UP -> 3
            else -> {
                session.invokeSiri()
                return 0
            }
        }
        val sent = session.sendCommandAsync(
            linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to action)),
        )
        return if (sent) 0 else -1
    }

    override fun onLaunchApp(appId: Int): Int {
        val session = activeSession.get() ?: return 0
        val url = appUrlForId(appId)
        val params = if (url.isNotEmpty()) linkedMapOf<String, Any?>("url" to url) else emptyMap()
        session.sendCommandAsync(linkedMapOf("type" to "requestUI", "params" to params))
        return 0
    }

    override fun onDial(number: String): Int {
        val session = activeSession.get() ?: return -1
        val sanitized = sanitizeDialNumber(number) ?: return -1
        val sent = session.sendCommandAsync(
            linkedMapOf("type" to "requestUI", "params" to linkedMapOf("url" to "tel:$sanitized")),
        )
        return if (sent) 0 else -1
    }

    override fun onDisableTouchInput(disabled: Boolean) {
        touchDisabled.set(disabled)
    }

    override fun onNightModeChanged(nightMode: Boolean) {
        this.carNightMode = nightMode
        applyEffectiveNightMode()
    }

    fun effectiveNightMode(): Boolean = when (settings.nightMode) {
        Mg4PlaySettings.NightMode.DAY -> false
        Mg4PlaySettings.NightMode.NIGHT -> true
        Mg4PlaySettings.NightMode.CAR -> carNightMode
    }

    private fun applyEffectiveNightMode() {
        activeSession.get()?.setNightMode(effectiveNightMode())
    }

    private fun onSettingsChanged(change: Mg4PlaySettingsActivity.SettingsChange) {
        if (!running.get()) return
        when (change) {
            Mg4PlaySettingsActivity.SettingsChange.NIGHT_MODE -> applyEffectiveNightMode()
            Mg4PlaySettingsActivity.SettingsChange.WIFI_CHANNEL -> {
                if (activeSession.get() == null && !wirelessRfcommActive.get() && settings.wirelessEnabled) {
                    runOnControl {
                        if (
                            activeSession.get() == null &&
                            !wirelessRfcommActive.get() &&
                            !Mg4PlaySessionState.isAndroidAutoPeerActive(appContext) &&
                            Mg4SoftApManager.isEnabled(appContext) == true
                        ) {
                            Mg4SoftApManager.restart(appContext)
                            refreshNetworkAndBonjour()
                        }
                    }
                }
            }
            Mg4PlaySettingsActivity.SettingsChange.CONNECTION -> {
                runOnControl { refreshNetworkAndBonjour() }
            }
            Mg4PlaySettingsActivity.SettingsChange.RESET -> {
                applyEffectiveNightMode()
                refreshClusterMediaSetting()
                clusterStreamRouter.updateEdgeFade(onCluster = true, edgeFade = settings.clusterEdgeFade)
                CarPlayProjectionTileService.onSettingsChanged()
                runOnControl { refreshNetworkAndBonjour() }
            }
            Mg4PlaySettingsActivity.SettingsChange.CLUSTER -> {
                refreshClusterMediaSetting()
                clusterStreamRouter.updateEdgeFade(onCluster = true, edgeFade = settings.clusterEdgeFade)
                CarPlayProjectionTileService.onSettingsChanged()
            }
            Mg4PlaySettingsActivity.SettingsChange.DISPLAY,
            Mg4PlaySettingsActivity.SettingsChange.FULLSCREEN,
            Mg4PlaySettingsActivity.SettingsChange.EV_TELEMETRY -> Unit
        }
    }

    private fun refreshClusterMediaSetting() {
        val cover = synchronized(nowPlayingLock) {
            val state = nowPlayingParser.current
            if (settings.clusterMediaEnabled && state.title.isNotEmpty()) {
                state.artworkTransferId?.let { artworkStore.get(it) }
            } else {
                null
            }
        }
        clusterMediaOverlay.refreshNow(cover)
    }

    override fun siriStatus(): Int =
        if (siriActive.get()) CarPlayService.SIRI_STATUS_ACTIVE else CarPlayService.SIRI_STATUS_IDLE

    // ── AirPlaySessionListener ───────────────────────────────────────────────

    override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
        if (activeSession.get() !== session) return
        // Store phone name for RUI CarPlayClient only; never log personal phone name.
        pendingPhoneName = info.name
        pendingPhoneBtMac = parseMacBytes(info.deviceId) ?: parseMacBytes(info.wifiMac)
    }

    override fun onSessionActive(session: AirPlaySession) {
        if (activeSession.get() !== session) return
        val wireless = !activeSessionWired
        silentYieldUntilNs = 0L
        Mg4PlayLog.i(TAG, "CarPlay AirPlay session active (wireless=$wireless)")
        cancelPendingStationRestore()
        session.setNightMode(effectiveNightMode())
        Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTED, wireless = wireless)
        CarPlayRuiBridge.startSession(
            phoneName = pendingPhoneName,
            bluetoothMac = pendingPhoneBtMac,
            wireless = wireless,
        )
        mediaBridgeProvider()?.sessionStarted()
        if (declaredForTile) {
            CarPlayProjectionTileService.onSessionActive()
            if (clusterStreamRouter.hasActiveOutput) {
                runOnControl { session.setClusterUiShown(true) }
            }
        } else {
            clusterMapOverlay.start()
        }
        val replayState: Mg4NowPlayingState
        val replayArt: ByteArray?
        synchronized(nowPlayingLock) {
            replayState = nowPlayingParser.current
            replayArt = replayState.artworkTransferId?.let { artworkStore.get(it) }
        }
        if (replayState.title.isNotEmpty()) {
            clusterMediaOverlay.onMetadata(
                title = replayState.title,
                album = replayState.album,
                artist = replayState.artist,
                coverBytes = replayArt,
                durationMs = replayState.durationMs,
            )
        }
        if (mediaPlaybackActive.get() || replayState.playing) {
            CarPlayRuiBridge.setPlaybackActive(true)
            mediaBridgeProvider()?.playback(true, replayState.elapsedSec)
            clusterMediaOverlay.onStatus(true, replayState.elapsedSec.toLong())
            clusterMediaOverlay.onPlaybackStarted()
        }
        updateState {
            copy(
                phase = ProjectionCoexistenceContract.PHASE_CONNECTED,
                wireless = wireless,
                androidAutoActive = false,
                statusDetail = if (wireless) "Connected (Wireless)" else "Connected (USB)",
            )
        }
        openActivity()
    }

    override fun onVideoFrameRendered(session: AirPlaySession) {
        if (activeSession.get() !== session) return
        updateState { copy(videoActive = true) }
    }

    override fun onHostUiRequested(session: AirPlaySession) {
        if (activeSession.get() !== session) return
        Mg4PlayLog.i(TAG, "iPhone requested OEM MG4 UI")
        CarPlayRuiBridge.notifyNativeUiLaunch(1)
    }

    override fun onDisableBluetoothRequested(session: AirPlaySession, deviceId: String) {
        if (activeSession.get() !== session) return
        val targetMac = normalizeDisableBluetoothMac(deviceId, pendingPhoneBtMac) ?: return
        Mg4PlayLog.i(TAG, "iPhone requested disableBluetooth; disconnecting HFP/A2DP for active CarPlay device")
        runOnControl {
            disconnectBluetoothProfilesForMac(targetMac)
        }
    }

    override fun onTransportError(message: String) {
        Mg4PlayLog.w(TAG, "AirPlay transport error: $message")
    }

    override fun onDebugLog(message: String) {
        if (message.startsWith("TRACE ")) return
        Mg4PlayLog.record("I", "MG4PlayAirPlay", message)
    }

    override fun onSessionEnded(session: AirPlaySession) {
        synchronized(sessionLock) {
            if (!activeSession.compareAndSet(session, null)) return
            Mg4PlayLog.i(TAG, "CarPlay AirPlay session ended")
            cleanupSessionResourcesLocked(publishIdle = true)
        }
    }

    // ── AirPlay TCP server (per-interface bind with dual-stack [::] fallback) ─

    private fun startAirPlayServer() {
        synchronized(lifecycleLock) {
            if (!running.get() || airPlayServers.isNotEmpty()) return
            rebindAirPlayServersLocked(emptyList())
        }
    }

    private fun stopAirPlayServer() {
        synchronized(lifecycleLock) {
            stopAirPlayServersLocked()
        }
    }

    private fun rebindAirPlayServersLocked(desiredHosts: List<String>) {
        if (!running.get()) return
        val diff = computeAirPlayBindDiff(airPlayServers.keys, desiredHosts)
        if (diff.toRemove.isEmpty() && diff.toAdd.isEmpty()) return

        // Close removed listeners first (e.g. wildcard [::] before binding explicit addresses so
        // Linux dual-stack sockets do not fail with EADDRINUSE), leaving untouched hosts bound!
        for (label in diff.toRemove) {
            airPlayServers.remove(label)?.let { bound ->
                runCatching { bound.server.close() }
                bound.acceptThread.interrupt()
            }
        }
        for (label in diff.toAdd) {
            val host = if (label == WILDCARD_BIND_LABEL) null else label
            bindOneAirPlayServerLocked(host)
        }
        if (airPlayServers.isEmpty()) {
            if (desiredHosts.isNotEmpty()) {
                Mg4PlayLog.w(
                    TAG,
                    "All explicit AirPlay binds failed for $desiredHosts; falling back to [::]:$airPlayPort",
                )
            }
            bindOneAirPlayServerLocked(null)
        }
    }

    private fun bindOneAirPlayServerLocked(host: String?): Boolean {
        val bindLabel = host ?: WILDCARD_BIND_LABEL
        if (airPlayServers.containsKey(bindLabel)) return true
        val addr = try {
            if (host == null) {
                InetAddress.getByName("::")
            } else {
                InetAddress.getByName(host.removeSurrounding("[", "]"))
            }
        } catch (error: Exception) {
            Mg4PlayLog.w(TAG, "Failed to resolve AirPlay bind host $bindLabel: ${error.message}")
            return false
        }
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(addr, airPlayPort))
            }
        } catch (error: Exception) {
            Mg4PlayLog.w(TAG, "Failed to bind AirPlay TCP server on $bindLabel:$airPlayPort: ${error.message}")
            return false
        }
        val thread = Thread({ acceptAirPlayLoop(server) }, "mg4play-airplay-accept-$bindLabel").apply {
            isDaemon = true
            start()
        }
        airPlayServers[bindLabel] = BoundAirPlayServer(bindLabel, server, thread)
        Mg4PlayLog.i(TAG, "AirPlay TCP server listening on $bindLabel:$airPlayPort")
        return true
    }

    private fun stopAirPlayServersLocked() {
        val toClose = airPlayServers.values.toList()
        airPlayServers.clear()
        for (bound in toClose) {
            runCatching { bound.server.close() }
            bound.acceptThread.interrupt()
        }
    }

    private fun acceptAirPlayLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                if (!running.get() || server.isClosed) return
                continue
            }
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            handleIncomingAirPlaySocket(socket)
        }
    }

    private fun handleIncomingAirPlaySocket(socket: Socket) {
        val mfi = mfiProvider()
        if (mfi == null) {
            Mg4PlayLog.w(TAG, "Rejecting AirPlay connection: MFi authenticator unavailable")
            runCatching { socket.close() }
            return
        }

        val wireless = !isWiredSocket(socket)
        if (wireless && !settings.wirelessEnabled) {
            Mg4PlayLog.i(TAG, "Rejecting incoming wireless AirPlay connection: wireless CarPlay is disabled in settings")
            runCatching { socket.close() }
            return
        }
        if (wireless && (isWiredIapRunning() || (activeSession.get() != null && activeSessionWired))) {
            Mg4PlayLog.i(TAG, "Rejecting incoming wireless AirPlay connection while wired USB CarPlay is active")
            runCatching { socket.close() }
            return
        }
        val withinUserWindow = System.nanoTime() <= userConnectWindowUntilNs
        if (wireless && !withinUserWindow && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Rejecting unsolicited wireless AirPlay connection while Android Auto holds lease")
            runCatching { socket.close() }
            updateState { copy(androidAutoActive = true) }
            return
        }
        if (!wireless && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Wired CarPlay AirPlay socket accepted while Android Auto active; requesting AA yield")
            Mg4PlaySessionState.requestAndroidAutoYield(appContext)
        }

        synchronized(sessionLock) {
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            if (wireless && (isWiredIapRunning() || (activeSession.get() != null && activeSessionWired))) {
                Mg4PlayLog.i(TAG, "Rejecting racing wireless AirPlay connection while wired USB CarPlay is active")
                runCatching { socket.close() }
                return
            }
            Mg4PlayLog.i(
                TAG,
                "Accepted incoming AirPlay connection (wireless=$wireless local=${socket.localAddress?.hostAddress})",
            )
            // Hold sessionLock across teardown + installation so neither a dying RFCOMM bootstrap
            // nor a previous session's onSessionEnded can clear the lease or destroy the new sink.
            // Never let an AirPlay socket close a live /dev/ipodout0 wired iAP2 session.
            teardownActiveSessionLocked(publishIdle = false, closeWiredIap = false)

            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = wireless)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_CONNECTING,
                    wireless = wireless,
                    videoActive = false,
                    statusDetail = "Handshaking with iPhone…",
                )
            }

            val width = surfaceWidth.takeIf { it >= 800 } ?: DEFAULT_WIDTH
            val height = surfaceHeight.takeIf { it >= 480 } ?: DEFAULT_HEIGHT
            val resolvedCluster = resolveClusterDisplayConfig()
            val config = buildAirPlayConfig(width, height, resolvedCluster.config)
            val clusterCfg = resolvedCluster.config
            val forTile = resolvedCluster.forTile
            declaredClusterWidth = clusterCfg?.widthPixels ?: 0
            declaredClusterHeight = clusterCfg?.heightPixels ?: 0
            declaredForTile = forTile
            CarPlayProjectionTileService.onSessionDeclared(
                forTile = forTile,
                width = declaredClusterWidth,
                height = declaredClusterHeight,
            )

            lateinit var mediaSink: Mg4CarPlayMediaSink
            mediaSink = Mg4CarPlayMediaSink(
                context = appContext,
                defaultWidth = width,
                defaultHeight = height,
                altDefaultWidth = declaredClusterWidth.takeIf { it > 0 } ?: CarPlayClusterPolicy.CLUSTER_MAP_WIDTH,
                altDefaultHeight = declaredClusterHeight.takeIf { it > 0 } ?: CarPlayClusterPolicy.CLUSTER_MAP_HEIGHT,
                onFirstFrameRendered = { streamType ->
                    if (streamType == Mg4CarPlayMediaSink.STREAM_TYPE_MAIN_SCREEN) {
                        updateState { copy(videoActive = true) }
                    }
                },
                onClusterStreamChanged = { active ->
                    handleClusterStreamChanged(mediaSink, active)
                },
                onMediaPlaybackChanged = { playing ->
                    mediaPlaybackActive.set(playing)
                    CarPlayRuiBridge.setPlaybackActive(playing)
                    val elapsedSec = if (playing) nowPlayingParser.current.elapsedSec else 0
                    mediaBridgeProvider()?.playback(playing, elapsedSec)
                    if (playing) {
                        clusterMediaOverlay.onPlaybackStarted()
                    }
                },
                onPhoneCallChanged = { inCall ->
                    CarPlayRuiBridge.setPhoneCallActive(inCall)
                },
                onSiriActiveChanged = { active ->
                    siriActive.set(active)
                },
                onDiagnostic = { msg ->
                    Mg4PlayLog.i(TAG, msg)
                },
            )
            synchronized(surfaceLock) {
                currentSurface.get()?.takeIf { it.isValid }?.let { mediaSink.setSurface(it) }
                activeMediaSink.set(mediaSink)
            }

            val mediaEngine = CarPlayMediaEngine(
                sink = mediaSink,
                microphoneEnabled = config.microphone,
            )
            mediaEngine.setIapTunnelHandler { tunnelStream ->
                attachAirPlayIapTunnel(tunnelStream, mfi, wireless = wireless)
            }

            val session = AirPlaySession(
                socket = socket,
                config = config,
                identity = identity,
                pairings = pairingStore,
                mfi = mfi,
                listener = this,
                media = mediaEngine,
            )
            activeSessionWired = !wireless
            activeSession.set(session)
            session.start()
        }
    }

    private fun attachAirPlayIapTunnel(
        tunnelStream: BlockingDuplexByteStream,
        mfi: MfiAuthenticator,
        wireless: Boolean,
    ): Boolean {
        if (!running.get()) return false
        return runCatching {
            iapTunnelExecutor.execute {
                val iapSession = Iap2Session.openTunnel(tunnelStream, traceContext = "airplay-tunnel")
                activeIapTunnelSession.getAndSet(iapSession)?.let { runCatching { it.close() } }
                val fileTransfer = Iap2FileTransferReceiver(
                    sendPacket = { iapSession.sendFileTransfer(it) },
                    onFileCompleted = ::handleIap2ArtworkReceived,
                    onFileCleared = ::handleIap2ArtworkCleared,
                    onFileStarted = ::handleIap2ArtworkStarted,
                )
                iapSession.setFileTransferListener { payload -> fileTransfer.onPacket(payload) }
                try {
                    if (wireless) {
                        // On wireless AirPlay iAP tunnels, NEVER run wired Iap2WiredControlClient
                        // (which sends USBHostTransport, 2400 mA PowerSourceUpdate, and 0x4301).
                        // Pass endpointProvider = { null } so only post-session iAP2 services run
                        // (identification/auth, Now Playing, vehicle status, location, Session 12 artwork).
                        val identification = buildTunnelIdentification(wireless = true)
                        Iap2WirelessControlClient(
                            session = iapSession,
                            mfi = Iap2MfiAuthenticationClient(mfi),
                        ).run(
                            identification = identification,
                            endpointProvider = { null },
                            timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                            vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                            onIncoming = ::handleIap2IncomingFrame,
                            onProgress = { msg -> Mg4PlayLog.i(TAG, "iAP2-tunnel(wireless): $msg") },
                        )
                    } else {
                        // Even on a wired AirPlay tunnel, never emit 0x4301 / dummy ::1 over an
                        // already-established AirPlay session.
                        val identification = buildTunnelIdentification(wireless = false)
                        Iap2WiredControlClient(
                            session = iapSession,
                            mfi = Iap2MfiAuthenticationClient(mfi),
                        ).run(
                            identification = identification,
                            endpointProvider = { null },
                            availableCurrentMilliAmps = WIRED_AVAILABLE_CURRENT_MA,
                            timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                            vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                            onIncoming = ::handleIap2IncomingFrame,
                            onProgress = { msg -> Mg4PlayLog.i(TAG, "iAP2-tunnel(wired): $msg") },
                        )
                    }
                } catch (error: Exception) {
                    if (running.get()) Mg4PlayLog.w(TAG, "iAP2 AirPlay tunnel stopped: ${error.message}")
                } finally {
                    iapSession.setFileTransferListener(null)
                    fileTransfer.reset()
                    activeIapTunnelSession.compareAndSet(iapSession, null)
                    runCatching { iapSession.close() }
                }
            }
            true
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Failed to schedule iAP2 tunnel worker: ${err.message}")
        }.getOrDefault(false)
    }

    // ── Wired USB CarPlay (MirroringControlService + /dev/ipodout0 iAP2) ────

    private fun startMirroringControlBridge() {
        val bridge = Mg4MirroringControlBridge(
            context = appContext,
            onDeviceConnected = ::onMirroringDeviceConnected,
            onDeviceDisconnected = ::onMirroringDeviceDisconnected,
        )
        mirroringBridge = bridge
        bridge.start()
    }

    private fun onMirroringDeviceConnected(device: MirroringDevice) {
        if (!running.get()) return
        Mg4PlayLog.i(
            TAG,
            "MirroringControl device connected: transport=${device.transport} port=${device.portNum} " +
                "vid=0x${device.vendorId.toString(16)} pid=0x${device.productId.toString(16)} node=${device.node}",
        )
        if (!device.isUsb) return

        // If a live wireless AirPlay session is already active (e.g. driver plugged in USB to
        // charge mid-drive), preserve it cleanly instead of hijacking/tearing down wireless sockets.
        val wirelessSessionActive = synchronized(sessionLock) {
            activeSession.get() != null && !activeSessionWired
        }
        if (wirelessSessionActive) {
            Mg4PlayLog.i(
                TAG,
                "Wired USB attached while wireless CarPlay session is active; preserving live wireless session",
            )
            return
        }

        val nodePath = resolveWiredDeviceNode(device.node)
        startWiredUsbIap2(nodePath, onlyIfIdle = false, deduplicateSameNode = true)
    }

    private fun maybeAttachExistingWiredIphone() {
        if (!running.get()) return
        if (!isWiredIphonePhysicallyAttached()) return
        if (isWiredIapRunning()) return
        val usbConfig = Mg4WiredUsbMonitor.readSystemProperty("sys.usb.config")
        Mg4PlayLog.i(TAG, "Already-attached wired iPhone detected at startup (sys.usb.config='$usbConfig'); starting iAP2")
        startWiredUsbIap2(DevIpodOutDuplexStream.DEFAULT_DEVICE_PATH, onlyIfIdle = true)
    }

    private fun cancelWiredIap() {
        synchronized(wiredStartLock) {
            wiredIapGen.incrementAndGet()
            wiredIapActive.set(false)
            activeWiredNodePath = null
        }
    }

    private fun startWiredUsbIap2(
        nodePath: String,
        onlyIfIdle: Boolean,
        deduplicateSameNode: Boolean = false,
    ) {
        val (myGen, shouldClosePrevious) = synchronized(wiredStartLock) {
            if (!running.get()) return
            val alreadyRunning = wiredIapActive.get() ||
                activeWiredIapStream.get() != null ||
                activeWiredIapSession.get() != null
            if (onlyIfIdle && alreadyRunning) {
                return
            }
            if (deduplicateSameNode && alreadyRunning && activeWiredNodePath == nodePath) {
                Mg4PlayLog.i(TAG, "Deduplicating wired USB attach: iAP2 already active on $nodePath")
                return
            }
            wiredIapActive.set(true)
            activeWiredNodePath = nodePath
            wiredIapGen.incrementAndGet() to alreadyRunning
        }
        silentYieldUntilNs = 0L
        // Cancel any in-flight BT RFCOMM bootstrap so BT and wired USB never collide on MFISocket.
        cancelWirelessRfcommBootstrap()
        if (shouldClosePrevious) closeWiredIapSession()
        runCatching {
            wiredIapExecutor.execute {
                try {
                    runWiredUsbIap2Session(myGen, nodePath)
                } finally {
                    synchronized(wiredStartLock) {
                        if (wiredIapGen.get() == myGen) {
                            wiredIapActive.set(false)
                            activeWiredNodePath = null
                        }
                    }
                    resetIdleIfNoAirPlaySession()
                }
            }
        }.onFailure { err ->
            synchronized(wiredStartLock) {
                if (wiredIapGen.get() == myGen) {
                    wiredIapActive.set(false)
                    activeWiredNodePath = null
                }
            }
            Mg4PlayLog.w(TAG, "Failed to schedule wired USB iAP2 worker: ${err.message}")
            resetIdleIfNoAirPlaySession()
        }
    }

    private fun onMirroringDeviceDisconnected(device: MirroringDevice?) {
        if (!running.get()) return
        if (device != null && !device.isUsb) return
        Mg4PlayLog.i(
            TAG,
            if (device != null) {
                "MirroringControl USB device disconnected: port=${device.portNum} node=${device.node}"
            } else {
                "MirroringControl USB device disconnected"
            },
        )
        handleWiredDeviceDetached()
    }

    private fun handleWiredDeviceDetached() {
        cancelWiredIap()
        runCatching {
            teardownExecutor.execute {
                closeWiredIapSession()
                val shouldTeardownWired = synchronized(sessionLock) {
                    activeSession.get() != null && activeSessionWired
                }
                if (shouldTeardownWired) {
                    Mg4PlayLog.i(TAG, "Closing active wired CarPlay AirPlay session after USB detach")
                    teardownActiveSession(publishIdle = true, closeWiredIap = true)
                } else {
                    resetIdleIfNoAirPlaySession()
                }
            }
        }
        runOnControl {
            wiredMonitor?.checkNow()
            refreshNetworkAndBonjour()
        }
    }

    private fun runWiredUsbIap2Session(gen: Long, nodePath: String) {
        if (!running.get() || wiredIapGen.get() != gen) return
        val mfi = mfiProvider()
        if (mfi == null) {
            Mg4PlayLog.w(TAG, "Wired USB iAP2 aborted: MFi authenticator unavailable")
            return
        }
        if (Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Wired USB iPhone connected: asking MG4Link to yield")
            Mg4PlaySessionState.requestAndroidAutoYield(appContext)
        }

        // Open /dev/ipodout0 immediately under single-owner lock so Identification + MFi Auth
        // unblock iOS NCM carrier bring-up and /dev/ipodout0 is never opened twice concurrently.
        val stream = openWiredIpodOutExclusive(gen, nodePath) ?: return
        var iapSession: Iap2Session? = null
        var controlClient: Iap2WiredControlClient? = null
        try {
            val installed = synchronized(sessionLock) {
                if (!running.get() || wiredIapGen.get() != gen) {
                    false
                } else {
                    if (activeSession.get() == null) {
                        Mg4PlaySessionState.publish(
                            appContext,
                            ProjectionCoexistenceContract.PHASE_CONNECTING,
                            wireless = false,
                        )
                        updateState {
                            copy(
                                phase = ProjectionCoexistenceContract.PHASE_CONNECTING,
                                wireless = false,
                                statusDetail = "USB CarPlay handshake…",
                            )
                        }
                    }
                    true
                }
            }
            if (!installed) return

            Mg4PlayLog.i(TAG, "Starting wired USB iAP2 session on $nodePath (awaiting usb0 IPv6 on 0x4300)")
            val session = Iap2Session.open(stream, traceContext = "usb-wired")
            iapSession = session
            activeWiredIapSession.getAndSet(session)?.let { runCatching { it.close() } }
            if (!running.get() || wiredIapGen.get() != gen) return

            val config = buildAirPlayConfig(surfaceWidth, surfaceHeight)
            val identification = buildIap2Identification(wireless = null)
            val fileTransfer = Iap2FileTransferReceiver(
                sendPacket = { session.sendFileTransfer(it) },
                onFileCompleted = ::handleIap2ArtworkReceived,
                onFileCleared = ::handleIap2ArtworkCleared,
                onFileStarted = ::handleIap2ArtworkStarted,
            )
            session.setFileTransferListener { payload -> fileTransfer.onPacket(payload) }
            try {
                val client = Iap2WiredControlClient(
                    session = session,
                    mfi = Iap2MfiAuthenticationClient(mfi),
                )
                controlClient = client
                activeWiredControlClient.set(client)
                // If usb0 already acquired IPv6 before the control client started, arm immediately.
                if (wiredInterface != null) {
                    client.notifyUsb0Ready()
                }
                client.run(
                    identification = identification,
                    endpointProvider = { resolveWiredEndpointForCarPlay(gen, config) },
                    availableCurrentMilliAmps = WIRED_AVAILABLE_CURRENT_MA,
                    timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                    vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                    onIncoming = ::handleIap2IncomingFrame,
                    onProgress = { msg -> Mg4PlayLog.i(TAG, "USB-iAP2: $msg") },
                )
            } finally {
                controlClient?.let { activeWiredControlClient.compareAndSet(it, null) }
                session.setFileTransferListener(null)
                fileTransfer.reset()
            }
        } catch (error: Exception) {
            if (running.get() && wiredIapGen.get() == gen) {
                Mg4PlayLog.w(TAG, "Wired USB iAP2 session stopped: ${error.message}")
            }
        } finally {
            synchronized(wiredDeviceOpenLock) {
                if (iapSession != null) activeWiredIapSession.compareAndSet(iapSession, null)
                activeWiredIapStream.compareAndSet(stream, null)
                runCatching { iapSession?.close() }
                runCatching { stream.close() }
            }
        }
    }

    private fun resolveWiredEndpointForCarPlay(gen: Long, config: AirPlayConfig): Iap2WiredCarPlayEndpoint? {
        if (!running.get() || wiredIapGen.get() != gen) return null
        val wired = waitForWiredInterfaceReady(gen)
        if (wired == null) {
            if (running.get() && wiredIapGen.get() == gen) {
                Mg4PlayLog.w(TAG, "Wired usb0 IPv6 not ready after ${WIRED_USB0_WAIT_MS} ms")
            }
            return null
        }
        if (!running.get() || wiredIapGen.get() != gen) return null
        val activeWired = synchronized(lifecycleLock) {
            if (wiredMonitor == null) {
                wiredInterface = wired
            }
            wiredInterface
        } ?: return null
        // Bind AirPlay ServerSocket + JmDNS synchronously on usb0 BEFORE returning 0x4301.
        refreshNetworkAndBonjour()
        if (!running.get() || wiredIapGen.get() != gen) return null
        Mg4PlayLog.i(TAG, "Resolved wired endpoint: ${activeWired.name}=${activeWired.ipv6Unscoped}:${config.port}")
        return Iap2WiredCarPlayEndpoint(
            ipv6Addresses = listOf(activeWired.ipv6Unscoped),
            airPlayPort = config.port,
            publicKey = identity.publicKeyHex,
            sourceVersion = config.sourceVersion,
            deviceIdentifier = config.deviceId,
        )
    }

    private fun waitForWiredInterfaceReady(gen: Long): Mg4WiredInterface? {
        val startNs = System.nanoTime()
        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(WIRED_USB0_WAIT_MS)
        val fallbackTriggerNs = startNs + TimeUnit.MILLISECONDS.toNanos(WIRED_UP_FALLBACK_GRACE_MS)
        var upCycleTriggered = false

        while (running.get() && wiredIapGen.get() == gen) {
            val found = wiredMonitor?.checkNow() ?: Mg4WiredUsbMonitor.findActiveWiredInterface()
            if (found != null && (wiredMonitor == null || wiredInterface != null)) return found

            val nowNs = System.nanoTime()
            if (nowNs >= deadlineNs) return null
            if (!upCycleTriggered && nowNs >= fallbackTriggerNs) {
                upCycleTriggered = true
                wiredMonitor?.ensureUsb0UpCycle { running.get() && wiredIapGen.get() == gen }
            }
            try {
                Thread.sleep(WIRED_USB0_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun openWiredIpodOutExclusive(gen: Long, nodePath: String): DevIpodOutDuplexStream? {
        var lastError: Exception? = null
        for (attempt in 1..WIRED_DEV_OPEN_RETRIES) {
            if (!running.get() || wiredIapGen.get() != gen) return null
            val opened = synchronized(wiredDeviceOpenLock) {
                if (!running.get() || wiredIapGen.get() != gen) return@synchronized null
                // Close any lingering stream before opening /dev/ipodout0 so usb_f_iap never sees
                // two concurrent opens against its single kernel struct f_ipodg.
                activeWiredIapSession.getAndSet(null)?.let { runCatching { it.close() } }
                activeWiredIapStream.getAndSet(null)?.let { runCatching { it.close() } }
                try {
                    val stream = DevIpodOutDuplexStream.open(nodePath)
                    activeWiredIapStream.set(stream)
                    stream
                } catch (err: Exception) {
                    lastError = err
                    null
                }
            }
            if (opened != null) return opened
            if (attempt < WIRED_DEV_OPEN_RETRIES) {
                try {
                    Thread.sleep(WIRED_DEV_OPEN_RETRY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        Mg4PlayLog.w(
            TAG,
            "Failed to open wired iAP2 device $nodePath after $WIRED_DEV_OPEN_RETRIES attempts: ${lastError?.message}",
        )
        return null
    }

    private fun closeWiredIapSession() {
        synchronized(wiredDeviceOpenLock) {
            activeWiredControlClient.set(null)
            activeWiredIapSession.getAndSet(null)?.let { runCatching { it.close() } }
            activeWiredIapStream.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    private fun isWiredIapRunning(): Boolean =
        wiredIapActive.get() ||
            activeWiredIapStream.get() != null ||
            activeWiredIapSession.get() != null

    private fun isWiredCarPlayActiveOrAttached(): Boolean =
        isWiredIapRunning() ||
            wiredInterface != null ||
            isWiredIphonePhysicallyAttached()

    private fun isSilentYieldWindowActive(): Boolean =
        System.nanoTime() < silentYieldUntilNs

    private fun cancelWirelessRfcommBootstrap(closeStream: Boolean = true) {
        synchronized(wirelessStartLock) {
            wirelessRfcommGen.incrementAndGet()
            wirelessRfcommActive.set(false)
        }
        activeRfcommSocket.getAndSet(null)?.let { runCatching { it.close() } }
        if (closeStream) {
            activeRfcommStream.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    private fun currentDeviceId(): String = identityStore.loadOrCreateDeviceId()

    private fun publishEarlyWirelessConnectingLease() {
        synchronized(sessionLock) {
            if (activeSession.get() != null) return
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_CONNECTING,
                    wireless = true,
                    statusDetail = "Preparing 5 GHz Wi-Fi hotspot…",
                )
            }
        }
    }

    // ── Wireless Bluetooth RFCOMM iAP2 bootstrap ─────────────────────────────

    private fun tryAutoConnectWireless(
        candidates: List<BluetoothDevice>,
        forceYieldAndroidAuto: Boolean,
        hotspotPrepared: Boolean = false,
        connectGen: Long = connectSessionGen.get(),
    ) {
        if (!running.get() || activeSession.get() != null || candidates.isEmpty()) {
            if (hotspotPrepared && activeSession.get() == null) resetIdleIfNoAirPlaySession()
            return
        }
        if (isWiredCarPlayActiveOrAttached()) {
            Mg4PlayLog.i(TAG, "Skipping wireless CarPlay bootstrap while wired USB CarPlay is active/attached")
            if (hotspotPrepared) resetIdleIfNoAirPlaySession()
            return
        }
        if (!forceYieldAndroidAuto && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Yielding wireless CarPlay bootstrap because Android Auto holds lease")
            if (hotspotPrepared) resetIdleIfNoAirPlaySession()
            return
        }
        if (!forceYieldAndroidAuto && wirelessRfcommActive.get()) {
            Mg4PlayLog.i(TAG, "Wireless BT iAP2 bootstrap already in flight; skipping duplicate attempt")
            return
        }
        val mfi = mfiProvider() ?: run {
            Mg4PlayLog.w(TAG, "Wireless bootstrap aborted: MFi authenticator unavailable")
            resetIdleIfNoAirPlaySession()
            return
        }
        if (!hotspotPrepared) {
            publishEarlyWirelessConnectingLease()
            ensureHotspotReadyAndRefresh(connectGen)
            if (!running.get() || connectSessionGen.get() != connectGen || isWiredCarPlayActiveOrAttached()) {
                resetIdleIfNoAirPlaySession()
                return
            }
        }
        val snap = wifiSnapshot
        if (snap == null || !snap.isHotspotInterface || !snap.hasHotspotCredentials) {
            Mg4PlayLog.w(TAG, "Wireless bootstrap waiting: MG4 SoftAP interface or credentials not ready yet")
            resetIdleIfNoAirPlaySession()
            updateState { copy(statusDetail = "Enable MG4 Wi-Fi hotspot for Wireless CarPlay") }
            return
        }
        val liveDeviceId = currentDeviceId()
        val (liveBtMac, liveBtMacSource) = identityStore.resolveBluetoothMac(liveDeviceId)
        val bssidBytes = snap.bssidBytes()
        Mg4PlayLog.i(
            TAG,
            "Wireless endpoint ready: iface=${snap.interfaceName} security=${snap.security} " +
                "channel=${snap.channel} bssidPresent=${bssidBytes != null} " +
                "ssidLen=${snap.ssid?.length ?: 0} pskLen=${snap.passphrase?.length ?: 0} " +
                "ips=${snap.advertisedIps} preferredIp=${snap.hasPreferredIp} btMacSource=$liveBtMacSource",
        )
        val config = buildAirPlayConfig(surfaceWidth, surfaceHeight)
        val identification = buildIap2Identification(
            wireless = Iap2WirelessIdentification(bluetoothMac = liveBtMac, ssid = snap.ssid!!),
        )

        // Never acquire sessionLock inside wirelessStartLock (AB-BA deadlock with
        // teardownActiveSessionLocked -> cancelWirelessRfcommBootstrap).
        var shouldResetIdle = false
        val myGen: Long? = synchronized(wirelessStartLock) {
            if (!running.get() || activeSession.get() != null || isWiredCarPlayActiveOrAttached()) {
                shouldResetIdle = true
                null
            } else if (!forceYieldAndroidAuto && wirelessRfcommActive.get()) {
                Mg4PlayLog.i(TAG, "Wireless BT iAP2 bootstrap already in flight; skipping duplicate attempt")
                null
            } else {
                wirelessRfcommActive.set(true)
                wirelessRfcommGen.incrementAndGet()
            }
        }
        if (myGen == null) {
            if (shouldResetIdle) resetIdleIfNoAirPlaySession()
            return
        }
        if (forceYieldAndroidAuto) {
            activeRfcommSocket.getAndSet(null)?.let { runCatching { it.close() } }
            activeRfcommStream.getAndSet(null)?.let { runCatching { it.close() } }
        }

        runCatching {
            rfcommExecutor.execute {
                try {
                    runWirelessRfcommSession(myGen, candidates, mfi, identification, config)
                } finally {
                    synchronized(wirelessStartLock) {
                        if (wirelessRfcommGen.get() == myGen) {
                            wirelessRfcommActive.set(false)
                        }
                    }
                    resetIdleIfNoAirPlaySession()
                }
            }
        }.onFailure { err ->
            synchronized(wirelessStartLock) {
                if (wirelessRfcommGen.get() == myGen) {
                    wirelessRfcommActive.set(false)
                }
            }
            Mg4PlayLog.w(TAG, "Failed to schedule wireless BT RFCOMM worker: ${err.message}")
            resetIdleIfNoAirPlaySession()
        }
    }

    private fun resolveLiveWirelessEndpoint(config: AirPlayConfig): Iap2WirelessCarPlayEndpoint? {
        val generation = runCatching { FirmwareInfo.getGeneration() }.getOrDefault(FirmwareInfo.Gen.UNKNOWN)
        val live = Mg4SoftApManager.readSnapshot(appContext, generation)
        var hostChanged = false
        val chosen = synchronized(lifecycleLock) {
            val previous = wifiSnapshot
            val selected = when {
                live != null && live.isHotspotInterface && live.hasPreferredHotspotCredentials -> {
                    wifiSnapshot = live
                    live
                }
                live != null && live.isHotspotInterface && live.hasHotspotCredentials -> {
                    if (previous != null && previous.isHotspotInterface && previous.hasPreferredHotspotCredentials) {
                        previous
                    } else {
                        wifiSnapshot = live
                        live
                    }
                }
                else -> previous?.takeIf { it.isHotspotInterface && it.hasHotspotCredentials }
            }
            if (selected != null && selected.preferredBonjourHost != previous?.preferredBonjourHost) {
                hostChanged = true
                if (running.get()) {
                    val bindHosts = desiredAirPlayBindHosts(selected, wiredInterface, settings.wirelessEnabled)
                    rebindAirPlayServersLocked(bindHosts)
                }
            }
            selected
        } ?: return null
        if (hostChanged) {
            runOnControl { refreshNetworkAndBonjour() }
        }
        val ssid = chosen.ssid?.takeIf { it.isNotBlank() } ?: return null
        if (chosen.advertisedIps.isEmpty()) return null
        val liveDeviceId = currentDeviceId()
        return runCatching {
            Iap2WirelessCarPlayEndpoint(
                ssid = ssid,
                passphrase = chosen.passphrase.orEmpty(),
                channel = chosen.channel,
                security = chosen.security,
                ipAddresses = chosen.advertisedIps,
                airPlayPort = config.port,
                deviceIdentifier = liveDeviceId,
                publicKey = identity.publicKeyHex,
                sourceVersion = config.sourceVersion,
                bssid = chosen.bssidBytes(),
            )
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Invalid live wireless endpoint snapshot: ${err.message}")
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun runWirelessRfcommSession(
        gen: Long,
        candidates: List<BluetoothDevice>,
        mfi: MfiAuthenticator,
        identification: Iap2IdentificationConfig,
        config: AirPlayConfig,
    ) {
        if (!running.get() || wirelessRfcommGen.get() != gen) return
        if (isWiredCarPlayActiveOrAttached()) return
        if (!hasBluetoothConnectPermission()) {
            Mg4PlayLog.w(TAG, "Wireless BT iAP2 skipped: missing BLUETOOTH_CONNECT permission")
            return
        }
        synchronized(sessionLock) {
            if (!running.get() || wirelessRfcommGen.get() != gen || activeSession.get() != null) return
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_CONNECTING,
                    wireless = true,
                    statusDetail = "Bluetooth iAP2 bootstrap…",
                )
            }
        }

        var connectedSocket: BluetoothSocket? = null
        for ((idx, device) in candidates.withIndex()) {
            if (!running.get() || wirelessRfcommGen.get() != gen || activeSession.get() != null || isWiredCarPlayActiveOrAttached()) {
                return
            }
            val socket = try {
                device.createInsecureRfcommSocketToServiceRecord(IAP2_BLUETOOTH_UUID)
            } catch (error: Exception) {
                Mg4PlayLog.w(TAG, "RFCOMM socket creation failed (candidate ${idx + 1}/${candidates.size}): ${error.message}")
                continue
            }
            activeRfcommSocket.set(socket)
            if (!running.get() || wirelessRfcommGen.get() != gen || activeSession.get() != null || isWiredCarPlayActiveOrAttached()) {
                activeRfcommSocket.compareAndSet(socket, null)
                runCatching { socket.close() }
                return
            }
            try {
                Mg4PlayLog.i(TAG, "Connecting wireless BT iAP2 RFCOMM socket (candidate ${idx + 1}/${candidates.size})")
                socket.connect()
                connectedSocket = socket
                break
            } catch (error: Exception) {
                activeRfcommSocket.compareAndSet(socket, null)
                runCatching { socket.close() }
                if (running.get() && wirelessRfcommGen.get() == gen) {
                    Mg4PlayLog.w(
                        TAG,
                        "Wireless BT iAP2 connect failed (candidate ${idx + 1}/${candidates.size}): ${error.message}",
                    )
                }
            }
        }

        val socket = connectedSocket ?: return
        var duplex: BluetoothRfcommDuplexStream? = null
        var iapSession: Iap2Session? = null
        val rfcommDone = AtomicBoolean(false)
        var midWaitArpFuture: ScheduledFuture<*>? = null
        try {
            duplex = BluetoothRfcommDuplexStream(socket)
            synchronized(sessionLock) {
                if (
                    !running.get() ||
                    wirelessRfcommGen.get() != gen ||
                    activeSession.get() != null ||
                    isWiredCarPlayActiveOrAttached()
                ) {
                    return
                }
                activeRfcommStream.getAndSet(duplex)?.let { runCatching { it.close() } }
            }

            if (!stationRestoreExecutor.isShutdown) {
                midWaitArpFuture = runCatching {
                    stationRestoreExecutor.schedule(
                        {
                            if (
                                running.get() &&
                                wirelessRfcommGen.get() == gen &&
                                !rfcommDone.get() &&
                                activeSession.get() == null
                            ) {
                                Mg4PlayLog.i(
                                    TAG,
                                    "Wireless BT iAP2 mid-wait check (arpClientConnected=${CarHotspotStatus.hasConnectedClient()})",
                                )
                            }
                        },
                        RFCOMM_MID_WAIT_ARP_LOG_SECONDS,
                        TimeUnit.SECONDS,
                    )
                }.getOrNull()
            }

            iapSession = Iap2Session.openWireless(duplex, traceContext = "bt-wireless")
            val fileTransfer = Iap2FileTransferReceiver(
                sendPacket = { iapSession.sendFileTransfer(it) },
                onFileCompleted = ::handleIap2ArtworkReceived,
                onFileCleared = ::handleIap2ArtworkCleared,
                onFileStarted = ::handleIap2ArtworkStarted,
            )
            iapSession.setFileTransferListener { payload -> fileTransfer.onPacket(payload) }
            try {
                Iap2WirelessControlClient(
                    session = iapSession,
                    mfi = Iap2MfiAuthenticationClient(mfi),
                ).run(
                    identification = identification,
                    endpointProvider = { resolveLiveWirelessEndpoint(config) },
                    timeoutMillis = RFCOMM_BOOTSTRAP_TIMEOUT_MS,
                    vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                    onIncoming = ::handleIap2IncomingFrame,
                    onProgress = { msg -> Mg4PlayLog.i(TAG, "BT-iAP2: $msg") },
                )
            } finally {
                iapSession.setFileTransferListener(null)
                fileTransfer.reset()
            }
        } catch (error: Exception) {
            if (running.get() && wirelessRfcommGen.get() == gen) {
                Mg4PlayLog.w(TAG, "Wireless BT iAP2 session ended: ${error.message}")
            }
        } finally {
            rfcommDone.set(true)
            midWaitArpFuture?.cancel(false)
            if (running.get() && wirelessRfcommGen.get() == gen && activeSession.get() == null) {
                Mg4PlayLog.i(
                    TAG,
                    "Wireless BT iAP2 exited without AirPlay session (arpClientConnected=${CarHotspotStatus.hasConnectedClient()})",
                )
            }
            if (duplex != null) activeRfcommStream.compareAndSet(duplex, null)
            activeRfcommSocket.compareAndSet(socket, null)
            runCatching { iapSession?.close() }
            runCatching { duplex?.close() }
            runCatching { socket.close() }
        }
    }

    private fun resetIdleIfNoAirPlaySession() {
        val becameIdle = synchronized(sessionLock) {
            if (
                activeSession.get() != null ||
                wirelessRfcommActive.get() ||
                activeRfcommStream.get() != null ||
                activeRfcommSocket.get() != null ||
                wiredIapActive.get() ||
                activeWiredIapStream.get() != null
            ) {
                return@synchronized false
            }
            synchronized(nowPlayingLock) {
                clusterMediaOverlay.clear()
                nowPlayingParser.reset()
                artworkStore.clear()
            }
            mediaPlaybackActive.set(false)
            mediaBridgeProvider()?.sessionEnded()
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_IDLE,
                    statusDetail = "Ready on port $airPlayPort",
                )
            }
            true
        }
        if (becameIdle && !isSilentYieldWindowActive()) {
            scheduleStationRestore()
        }
    }

    // ── iAP2 NowPlaying, File Transfer artwork & RUI bridge ──────────────────

    private fun handleIap2IncomingFrame(frame: Iap2Frame) {
        synchronized(nowPlayingLock) {
            val delta = nowPlayingParser.accept(frame) ?: return
            val state = delta.state
            val sessionLive = activeSession.get() != null
            if (delta.metadataChanged) {
                val rawArt = state.artworkTransferId?.let { artworkStore.get(it) }
                publishNowPlayingMetadata(state, rawArt)
                if (sessionLive) {
                    clusterMediaOverlay.onMetadata(
                        title = state.title,
                        album = state.album,
                        artist = state.artist,
                        coverBytes = rawArt,
                        durationMs = state.durationMs,
                    )
                }
            }
            if (delta.playbackChanged) {
                mediaPlaybackActive.set(state.playing)
                mediaBridgeProvider()?.playback(state.playing, state.elapsedSec)
                if (sessionLive) {
                    CarPlayRuiBridge.setPlaybackActive(state.playing)
                    clusterMediaOverlay.onStatus(state.playing, state.elapsedSec.toLong())
                }
            }
        }
    }

    private fun handleIap2ArtworkStarted(transferId: Int) {
        synchronized(nowPlayingLock) {
            // Invalidate any stale cover cached under a reused iOS transferId before new bytes arrive.
            artworkStore.remove(transferId)
        }
    }

    private fun handleIap2ArtworkReceived(transferId: Int, rawBytes: ByteArray) {
        synchronized(nowPlayingLock) {
            artworkStore.put(transferId, rawBytes)
            val state = nowPlayingParser.current
            if (state.artworkTransferId == transferId && state.title.isNotEmpty()) {
                publishNowPlayingMetadata(state, rawBytes)
                if (activeSession.get() != null) {
                    clusterMediaOverlay.onArtwork(rawBytes)
                }
            }
        }
    }

    private fun handleIap2ArtworkCleared(transferId: Int) {
        synchronized(nowPlayingLock) {
            artworkStore.remove(transferId)
            val state = nowPlayingParser.current
            if (state.artworkTransferId == transferId) {
                publishNowPlayingMetadata(state, null)
                if (activeSession.get() != null) {
                    clusterMediaOverlay.onArtwork(null)
                }
            }
        }
    }

    private fun publishNowPlayingMetadata(state: Mg4NowPlayingState, rawArt: ByteArray?) {
        val bridge = mediaBridgeProvider() ?: return
        bridge.metadataWithRawArt(
            title = state.title,
            artist = state.artist,
            album = state.album,
            rawArtBytes = rawArt,
            durationMs = state.durationMs,
        )
    }

    // ── Wired usb0, SoftAP 5 GHz readiness & Bonjour ─────────────────────────

    private fun startWiredUsbMonitor() {
        val monitor = Mg4WiredUsbMonitor { iface ->
            synchronized(lifecycleLock) {
                wiredInterface = iface
            }
            if (iface != null) {
                activeWiredControlClient.get()?.notifyUsb0Ready()
            }
            runOnControl { refreshNetworkAndBonjour() }
        }
        wiredMonitor = monitor
        monitor.start()
    }

    /**
     * Applies MG4Link-equivalent single-radio MT6630 precautions (pausing car Wi-Fi station `wlan0`
     * first, forcing 5 GHz band + UNII-1 channel 36–48, restarting a 2.4 GHz AP once before
     * connecting) and polls `Mg4SoftApManager.readSnapshot()` only (without rebuilding Bonjour on
     * every tick) until the firmware-preferred IP family arrives (IPv4 on SWI68/69/86/131/165/173,
     * IPv6 on SWI132/133), falling back to any alternate IP family only at timeout, then calling
     * [refreshNetworkAndBonjour] once.
     */
    private fun ensureHotspotReadyAndRefresh(connectGen: Long = connectSessionGen.get()) {
        cancelPendingStationRestore()
        val wasAlreadyEnabled = Mg4SoftApManager.isEnabled(appContext) == true
        val ready = Mg4SoftApManager.ensure5GhzReady(appContext, pauseStation = true)
        if (ready && !wasAlreadyEnabled) {
            hotspotOwnedByUs.set(true)
        }
        val generation = runCatching { FirmwareInfo.getGeneration() }.getOrDefault(FirmwareInfo.Gen.UNKNOWN)
        val deadline = System.nanoTime() + SOFTAP_WAIT_TIMEOUT_NS
        var fallbackSnap: Mg4WifiEndpointSnapshot? = null
        while (running.get() && connectSessionGen.get() == connectGen) {
            val snap = Mg4SoftApManager.readSnapshot(appContext, generation)
            if (snap != null && snap.isHotspotInterface && snap.hasHotspotCredentials) {
                fallbackSnap = snap
                if (snap.hasPreferredHotspotCredentials) {
                    synchronized(lifecycleLock) { wifiSnapshot = snap }
                    break
                }
            }
            if (System.nanoTime() >= deadline) {
                if (fallbackSnap != null) {
                    Mg4PlayLog.w(
                        TAG,
                        "Preferred IP family did not appear within ${SOFTAP_WAIT_TIMEOUT_NS / 1_000_000L} ms; " +
                            "falling back to alternate SoftAP IPs=${fallbackSnap.advertisedIps}",
                    )
                    synchronized(lifecycleLock) { wifiSnapshot = fallbackSnap }
                }
                break
            }
            try {
                Thread.sleep(SOFTAP_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (running.get() && connectSessionGen.get() == connectGen) {
            refreshNetworkAndBonjour()
        }
    }

    private fun cancelPendingStationRestore() {
        stationRestoreGen.incrementAndGet()
        synchronized(stationRestoreLock) {
            stationRestoreFuture?.cancel(false)
            stationRestoreFuture = null
        }
    }

    private fun scheduleStationRestore() {
        if (!running.get()) return
        if (isSilentYieldWindowActive() || Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Skipping station restore: Android Auto peer active or silent yield in progress")
            return
        }
        val delaySec = settings.stationRestoreDelaySeconds.toLong().coerceAtLeast(1L)
        val myGen = stationRestoreGen.incrementAndGet()
        synchronized(stationRestoreLock) {
            stationRestoreFuture?.cancel(false)
            if (stationRestoreExecutor.isShutdown) return
            stationRestoreFuture = runCatching {
                stationRestoreExecutor.schedule({
                    if (!running.get() || stationRestoreGen.get() != myGen) return@schedule
                    if (activeSession.get() != null || wirelessRfcommActive.get() || activeRfcommStream.get() != null) {
                        return@schedule
                    }
                    if (isSilentYieldWindowActive() || Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
                        Mg4PlayLog.i(TAG, "Cancelled scheduled station restore: Android Auto peer active")
                        return@schedule
                    }
                    if (hotspotOwnedByUs.compareAndSet(true, false)) {
                        runCatching { Mg4SoftApManager.disable(appContext) }
                    }
                    if (
                        !running.get() ||
                        stationRestoreGen.get() != myGen ||
                        isSilentYieldWindowActive() ||
                        Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)
                    ) {
                        return@schedule
                    }
                    runCatching { Mg4SoftApManager.restorePausedStation(appContext) }
                    if (
                        running.get() &&
                        stationRestoreGen.get() == myGen &&
                        !isSilentYieldWindowActive() &&
                        !Mg4PlaySessionState.isAndroidAutoPeerActive(appContext) &&
                        Mg4SoftApManager.isEnabled(appContext) != true
                    ) {
                        runCatching { Mg4SoftApManager.scanChannelsSoon(appContext) }
                    }
                }, delaySec, TimeUnit.SECONDS)
            }.getOrNull()
        }
    }

    private fun refreshNetworkAndBonjour() {
        if (!running.get()) return
        val generation = runCatching { FirmwareInfo.getGeneration() }.getOrDefault(FirmwareInfo.Gen.UNKNOWN)
        val snap = Mg4SoftApManager.readSnapshot(appContext, generation)
        val liveDeviceId = currentDeviceId()
        val wirelessSessionActive = activeSession.get() != null && !activeSessionWired
        val (wired, bonjourTargets) = synchronized(lifecycleLock) {
            if (!running.get()) return
            wifiSnapshot = snap
            val currentWired = wiredInterface

            // Diff per-interface AirPlay TCP ServerSockets so adding/removing usb0 or ap0 never
            // closes untouched interfaces.
            val bindHosts = desiredAirPlayBindHosts(snap, currentWired, settings.wirelessEnabled)
            rebindAirPlayServersLocked(bindHosts)
            val targets = desiredBonjourTargets(
                snap = snap,
                wired = currentWired,
                wirelessEnabled = settings.wirelessEnabled,
                wirelessSessionActive = wirelessSessionActive,
                deviceId = liveDeviceId,
            )
            currentWired to targets
        }

        // Start/close JmDNS strictly OUTSIDE lifecycleLock (and close asynchronously) so
        // blocking JmDNS network I/O never stalls lifecycleLock or controlExecutor.
        syncBonjourTargets(bonjourTargets, liveDeviceId)

        val summary = buildString {
            if (snap != null) {
                append(snap.interfaceName)
                append(": ")
                append(snap.advertisedIps.joinToString(", ").ifEmpty { "no IP" })
            }
            if (wired != null) {
                if (isNotEmpty()) append(" · ")
                append(wired.name).append(": ").append(wired.ipv6Unscoped)
            }
        }
        updateState {
            copy(
                networkSummary = summary,
                androidAutoActive = Mg4PlaySessionState.isAndroidAutoPeerActive(appContext),
            )
        }
    }

    private fun syncBonjourTargets(targets: List<BonjourTarget>, liveDeviceId: String) {
        if (!running.get()) return
        synchronized(bonjourSyncLock) {
            if (!running.get()) return
            val effectiveTargets = if (targets.isEmpty()) {
                listOf(BonjourTarget(key = "$BONJOUR_NSD_KEY|$liveDeviceId", host = null, ifaceName = null))
            } else {
                targets
            }
            val desiredKeys = effectiveTargets.mapTo(LinkedHashSet()) { it.key }
            val toClose = ArrayList<CarPlayBonjour>()
            val toCreate = ArrayList<BonjourTarget>()

            synchronized(lifecycleLock) {
                if (!running.get()) return
                desiredBonjourKeys = desiredKeys
                val it = bonjourEntries.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (entry.key !in desiredKeys) {
                        toClose.add(entry.value)
                        it.remove()
                    }
                }
                for (target in effectiveTargets) {
                    if (target.key !in bonjourEntries) {
                        toCreate.add(target)
                    }
                }
            }

            if (toClose.isNotEmpty()) {
                closeBonjourListAsync(toClose)
            }
            if (toCreate.isEmpty()) return

            val config = buildAirPlayConfig(surfaceWidth, surfaceHeight)
            for (target in toCreate) {
                if (!running.get()) return
                val created = createAndStartBonjour(target, config) ?: continue
                var keep = false
                synchronized(lifecycleLock) {
                    if (running.get() && target.key in desiredBonjourKeys && !bonjourEntries.containsKey(target.key)) {
                        bonjourEntries[target.key] = created
                        keep = true
                    }
                }
                if (!keep) {
                    closeBonjourListAsync(listOf(created))
                }
            }
        }
    }

    private fun createAndStartBonjour(target: BonjourTarget, config: AirPlayConfig): CarPlayBonjour? =
        runCatching {
            val instance = if (target.host == null) {
                CarPlayBonjour(
                    context = appContext,
                    config = config,
                    identity = identity,
                    useInterfaceMdns = false,
                    onEvent = { ev -> Mg4PlayLog.i(TAG, "Bonjour(NSD): ${ev.diagnosticSummary()}") },
                )
            } else {
                CarPlayBonjour(
                    context = appContext,
                    config = config,
                    identity = identity,
                    advertisedHost = target.host,
                    useInterfaceMdns = true,
                    ifaceName = target.ifaceName,
                    onEvent = { ev -> Mg4PlayLog.i(TAG, "Bonjour(${target.host}): ${ev.diagnosticSummary()}") },
                )
            }
            try {
                instance.start()
                if (target.host != null) {
                    Mg4PlayLog.i(
                        TAG,
                        "Bonjour advertising _airplay._tcp on ${target.host}:$airPlayPort (iface=${target.ifaceName ?: "auto"})",
                    )
                }
                instance
            } catch (err: Exception) {
                closeBonjourListAsync(listOf(instance))
                throw err
            }
        }.onFailure { err ->
            val label = target.host ?: "NSD"
            Mg4PlayLog.w(TAG, "Bonjour($label) failed: ${err.message}")
        }.getOrNull()

    private fun clearBonjourSeenServices() {
        val snapshot = synchronized(lifecycleLock) { bonjourEntries.values.toList() }
        for (instance in snapshot) {
            runCatching { instance.clearSeenServices() }
        }
    }

    private fun closeBonjourListAsync(instances: List<CarPlayBonjour>) {
        if (instances.isEmpty()) return
        runCatching {
            bonjourCloseExecutor.execute {
                for (instance in instances) {
                    runCatching { instance.close() }
                }
            }
        }.onFailure {
            for (instance in instances) {
                runCatching { instance.close() }
            }
        }
    }

    private fun closeBonjourInstances(async: Boolean = true) {
        val toClose = synchronized(lifecycleLock) {
            desiredBonjourKeys = emptySet()
            val list = bonjourEntries.values.toList()
            bonjourEntries.clear()
            list
        }
        if (async) {
            closeBonjourListAsync(toClose)
        } else {
            toClose.forEach { runCatching { it.close() } }
        }
    }

    // ── Teardown & helpers ───────────────────────────────────────────────────

    private fun teardownActiveSession(
        publishIdle: Boolean,
        scheduleRestore: Boolean = true,
        closeWiredIap: Boolean = false,
    ) {
        synchronized(sessionLock) {
            teardownActiveSessionLocked(publishIdle, scheduleRestore, closeWiredIap)
        }
    }

    private fun teardownActiveSessionLocked(
        publishIdle: Boolean,
        scheduleRestore: Boolean = true,
        closeWiredIap: Boolean = false,
    ) {
        cancelWirelessRfcommBootstrap()
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
        if (closeWiredIap) {
            cancelWiredIap()
            closeWiredIapSession()
        }
        val previousSession = activeSession.getAndSet(null)
        previousSession?.let { runCatching { it.close() } }
        // Preserve pre-session iAP2 Now Playing metadata & Session 12 artwork when transitioning
        // directly from idle/bootstrap into a fresh AirPlay session (publishIdle == false with no
        // prior AirPlaySession or MediaSink to tear down).
        val hadActiveSessionOrSink = previousSession != null || activeMediaSink.get() != null
        if (hadActiveSessionOrSink || publishIdle) {
            cleanupSessionResourcesLocked(publishIdle, scheduleRestore)
        }
    }

    private fun cleanupSessionResourcesLocked(publishIdle: Boolean, scheduleRestore: Boolean = true) {
        activeSessionWired = false
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
        clearBonjourSeenServices()
        val sink = synchronized(surfaceLock) {
            activeMediaSink.getAndSet(null)
        }
        clusterStreamRouter.stopStream { inputSurface ->
            sink?.setSurface(inputSurface, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
        }
        sink?.let { runCatching { it.close() } }
        declaredClusterWidth = 0
        declaredClusterHeight = 0
        declaredForTile = false
        clusterMapOverlay.stop()
        CarPlayProjectionTileService.onSessionEnded()
        synchronized(nowPlayingLock) {
            clusterMediaOverlay.clear()
            nowPlayingParser.reset()
            artworkStore.clear()
        }
        mediaPlaybackActive.set(false)
        siriActive.set(false)
        pendingPhoneName = ""
        pendingPhoneBtMac = null
        mediaBridgeProvider()?.sessionEnded()
        CarPlayRuiBridge.endSession()
        if (publishIdle) {
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_IDLE,
                    videoActive = false,
                    statusDetail = "Ready on port $airPlayPort",
                )
            }
            if (scheduleRestore && !isSilentYieldWindowActive()) {
                scheduleStationRestore()
            }
            // Refresh Bonjour in case usb0 was suppressed while a wireless session was active.
            runOnControl { refreshNetworkAndBonjour() }
        }
    }

    private fun runMfiSelfCheck() {
        val mfi = mfiProvider() as? Mg4MfiSocketAuthenticator ?: return
        val result = runCatching { mfi.selfCheck() }.getOrElse { err ->
            MfiSelfCheckResult(ok = false, error = err.message ?: err.javaClass.simpleName)
        }
        if (result.ok) {
            Mg4PlayLog.i(
                TAG,
                "MFi self-check OK: ${result.chipDescription} cert=${result.certificateBytes}B sign=${result.signLatencyMs}ms",
            )
        } else {
            Mg4PlayLog.w(TAG, "MFi self-check failed: ${result.error}")
        }
        updateState { copy(mfiResult = result) }
    }

    private fun initialDisplaySize(): Pair<Int, Int> {
        val knownW = lastKnownSurfaceWidth
        val knownH = lastKnownSurfaceHeight
        if (knownW >= 800 && knownH >= 480) return knownW to knownH
        return runCatching {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            val pt = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealSize(pt)
            if (pt.x >= 800 && pt.y >= 480) pt.x to pt.y else DEFAULT_WIDTH to DEFAULT_HEIGHT
        }.getOrDefault(DEFAULT_WIDTH to DEFAULT_HEIGHT)
    }

    private data class ResolvedClusterDisplay(
        val config: AirPlayDisplayConfig?,
        val forTile: Boolean,
    )

    private fun handleClusterStreamChanged(sink: Mg4CarPlayMediaSink, active: Boolean) {
        synchronized(sessionLock) {
            if (activeMediaSink.get() !== sink) return
            if (!active) {
                clusterStreamRouter.stopStream { inputSurface ->
                    sink.setSurface(inputSurface, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
                }
                clusterMapOverlay.onStreamActiveChanged(false)
                return
            }
            val width = declaredClusterWidth
            val height = declaredClusterHeight
            if (width <= 0 || height <= 0) {
                sink.setSurface(null, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
                return
            }
            if (declaredForTile) {
                clusterStreamRouter.startStream(
                    codecWidth = width,
                    codecHeight = height,
                    onCluster = false,
                    edgeFade = false,
                ) { inputSurface ->
                    sink.setSurface(inputSurface, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
                }
            } else {
                if (
                    !settings.clusterMapEnabled ||
                    settings.mapTarget != Mg4PlaySettings.MapTarget.CLUSTER ||
                    CarPlayClusterPollHub.findClusterDisplay(appContext) == null
                ) {
                    sink.setSurface(null, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
                    return
                }
                clusterStreamRouter.startStream(
                    codecWidth = width,
                    codecHeight = height,
                    onCluster = true,
                    edgeFade = settings.clusterEdgeFade,
                ) { inputSurface ->
                    sink.setSurface(inputSurface, Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)
                }
                clusterMapOverlay.onStreamActiveChanged(true)
            }
        }
    }

    private fun resolveClusterDisplayConfig(): ResolvedClusterDisplay {
        if (!settings.clusterMapEnabled) return ResolvedClusterDisplay(null, forTile = false)
        return when (settings.mapTarget) {
            Mg4PlaySettings.MapTarget.CLUSTER -> {
                if (CarPlayClusterPollHub.findClusterDisplay(appContext) == null) {
                    ResolvedClusterDisplay(null, forTile = false)
                } else {
                    val (cw, _) = CarPlayClusterPolicy.clusterMapResolution()
                    ResolvedClusterDisplay(
                        config = CarPlayClusterDisplay.squareConfig(
                            sidePixels = cw,
                            content = settings.clusterMapContent,
                        ),
                        forTile = false,
                    )
                }
            }
            Mg4PlaySettings.MapTarget.DASH -> {
                val hasTile = (settings.tileWidth > 0 && settings.tileHeight > 0) ||
                    CarPlayProjectionTileService.hasAttachedClient ||
                    CarPlayProjectionTileService.lenderInstalled(appContext.packageManager, appContext.packageName)
                if (!hasTile) {
                    ResolvedClusterDisplay(null, forTile = false)
                } else {
                    ResolvedClusterDisplay(
                        config = CarPlayClusterDisplay.tileConfig(
                            widthPixels = settings.tileWidth,
                            heightPixels = settings.tileHeight,
                            content = settings.clusterMapContent,
                        ),
                        forTile = true,
                    )
                }
            }
        }
    }

    internal fun buildAirPlayConfig(
        width: Int,
        height: Int,
        clusterConfig: AirPlayDisplayConfig? = resolveClusterDisplayConfig().config,
    ): AirPlayConfig {
        val safeW = width.coerceIn(800, 1920)
        val safeH = height.coerceIn(480, 1080)
        val widthMm = settings.uiSize.widthMillimeters
        val liveDeviceId = currentDeviceId()
        val (liveBtMac, _) = identityStore.resolveBluetoothMac(liveDeviceId)
        return AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = liveDeviceId,
            btMac = liveBtMac,
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
            main = AirPlayDisplayConfig(
                widthPixels = safeW,
                heightPixels = safeH,
                widthPhysicalMm = widthMm,
                heightPhysicalMm = null,
                fps = 60,
            ),
            cluster = clusterConfig,
            port = airPlayPort,
            entertainmentSampleRate = 48_000,
            hevc = false,
            microphone = true,
            rightHandDrive = settings.rightHandDrive,
            manufacturer = "MG",
            model = "MG4Play",
            oemLabel = "MG4",
            nightMode = effectiveNightMode(),
        )
    }

    internal fun buildTunnelIdentification(
        wireless: Boolean,
        snapshotOverride: Mg4WifiEndpointSnapshot? = null,
        snapshotFallbackReader: () -> Mg4WifiEndpointSnapshot? = {
            runCatching {
                val generation = FirmwareInfo.getGeneration()
                Mg4SoftApManager.readSnapshot(appContext, generation)
            }.getOrNull()
        },
    ): Iap2IdentificationConfig {
        if (!wireless) return buildIap2Identification(wireless = null)
        val liveDeviceId = currentDeviceId()
        val (liveBtMac, _) = identityStore.resolveBluetoothMac(liveDeviceId)
        val liveSsid = sanitizeWirelessSsid(snapshotOverride?.ssid)
            ?: sanitizeWirelessSsid(wifiSnapshot?.ssid)
            ?: sanitizeWirelessSsid(snapshotFallbackReader()?.ssid)
            ?: DEFAULT_WIRELESS_SSID
        return buildIap2Identification(
            wireless = Iap2WirelessIdentification(bluetoothMac = liveBtMac, ssid = liveSsid),
        )
    }

    internal fun buildIap2Identification(wireless: Iap2WirelessIdentification?): Iap2IdentificationConfig {
        val liveDeviceId = currentDeviceId()
        return Iap2IdentificationConfig(
            name = "MG4Play",
            modelIdentifier = "MG4Play",
            manufacturer = "MG",
            serialNumber = "MG4PLAY-${liveDeviceId.replace(":", "")}",
            firmwareVersion = BuildConfig.VERSION_NAME,
            hardwareVersion = "MT2712",
            carPlayUsbInterfaceNumber = WIRED_CARPLAY_USB_INTERFACE_NUMBER,
            language = Locale.getDefault().language.ifBlank { "en" },
            externalAccessoryProtocol = "com.mg4play.carplay",
            wireless = wireless,
            vehicleStatusEnabled = settings.evTelemetryEnabled,
            chargingConnectors = EvChargingConnectors.CCS2_TYPE2,
        )
    }

    private fun isWiredSocket(socket: Socket): Boolean {
        val local = socket.localAddress ?: return false
        val wired = wiredInterface ?: return false
        return local is Inet6Address &&
            local.hostAddress?.substringBefore('%').equals(wired.ipv6Unscoped, ignoreCase = true)
    }

    private fun waitForAndroidAutoRelease() {
        val deadline = System.nanoTime() + AA_YIELD_WAIT_NS
        while (running.get() && System.nanoTime() < deadline) {
            if (!Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) return
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findWirelessBluetoothCandidates(allowManualFallback: Boolean): List<BluetoothDevice> {
        if (!hasBluetoothConnectPermission()) return emptyList()
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = bm?.adapter ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices.orEmpty().toList() }.getOrDefault(emptyList())
        if (bonded.isEmpty()) return emptyList()

        val byAddress = LinkedHashMap<String, BluetoothDevice>(bonded.size)
        val infos = ArrayList<BtCandidateInfo>(bonded.size)
        for (device in bonded) {
            val addr = runCatching { device.address?.trim()?.uppercase(Locale.ROOT) }.getOrNull() ?: continue
            byAddress[addr] = device
            infos.add(
                BtCandidateInfo(
                    address = addr,
                    name = safeDeviceName(device),
                    uuids = safeDeviceUuids(device),
                    connected = isBluetoothDeviceConnected(device, addr),
                ),
            )
        }

        val plan = selectWirelessCandidates(infos, allowManualFallback = allowManualFallback)
        for (addr in plan.sdpFetchAddresses) {
            byAddress[addr]?.let { dev ->
                runCatching { dev.fetchUuidsWithSdp() }
            }
        }
        return plan.orderedAddresses.mapNotNull { byAddress[it] }
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice, normalizedAddress: String): Boolean {
        if (normalizedAddress in aclConnectedBtMacs) return true
        return runCatching {
            BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean == true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectBluetoothProfilesForMac(targetMac: String) {
        if (!hasBluetoothConnectPermission()) return
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return
        val normalizedTarget = Mg4NetworkPolicy.normalizeUsableMac(targetMac) ?: return
        val bondedMatch = runCatching {
            adapter.bondedDevices?.firstOrNull { dev ->
                Mg4NetworkPolicy.normalizeUsableMac(dev.address) == normalizedTarget
            }
        }.getOrNull()

        val profiles = intArrayOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            BT_PROFILE_A2DP_SINK,
            BT_PROFILE_HEADSET_CLIENT,
        )
        for (profile in profiles) {
            try {
                adapter.getProfileProxy(
                    appContext,
                    object : BluetoothProfile.ServiceListener {
                        override fun onServiceConnected(connectedProfile: Int, proxy: BluetoothProfile) {
                            try {
                                val matchingDevice = try {
                                    proxy.connectedDevices?.firstOrNull { dev ->
                                        Mg4NetworkPolicy.normalizeUsableMac(dev.address) == normalizedTarget
                                    }
                                } catch (_: Throwable) {
                                    null
                                } ?: bondedMatch
                                if (matchingDevice != null) {
                                    val disconnected = try {
                                        proxy.javaClass
                                            .getMethod("disconnect", BluetoothDevice::class.java)
                                            .invoke(proxy, matchingDevice) as? Boolean
                                    } catch (err: Throwable) {
                                        Mg4PlayLog.w(
                                            TAG,
                                            "BT profile $connectedProfile disconnect invocation failed: ${err.message}",
                                        )
                                        null
                                    }
                                    Mg4PlayLog.i(
                                        TAG,
                                        "Disconnected BT profile=$connectedProfile for CarPlay iPhone (ok=$disconnected)",
                                    )
                                }
                            } catch (err: Throwable) {
                                Mg4PlayLog.w(TAG, "BT profile $connectedProfile disconnect failed: ${err.message}")
                            } finally {
                                try {
                                    adapter.closeProfileProxy(connectedProfile, proxy)
                                } catch (_: Throwable) {
                                }
                            }
                        }

                        override fun onServiceDisconnected(disconnectedProfile: Int) = Unit
                    },
                    profile,
                )
            } catch (err: Throwable) {
                Mg4PlayLog.w(TAG, "getProfileProxy($profile) failed: ${err.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String? {
        if (!hasBluetoothConnectPermission()) return null
        return runCatching { device.name }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceUuids(device: BluetoothDevice): List<String> {
        if (!hasBluetoothConnectPermission()) return emptyList()
        return runCatching {
            device.uuids?.mapNotNull { it?.uuid?.toString() }.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun registerBluetoothReceiver() {
        if (!btReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                btReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure {
            btReceiverRegistered.set(false)
        }
    }

    private fun unregisterBluetoothReceiver() {
        if (!btReceiverRegistered.compareAndSet(true, false)) return
        runCatching { appContext.unregisterReceiver(btReceiver) }
    }

    private fun registerWifiApReceiver() {
        if (!wifiApReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter(ACTION_WIFI_AP_STATE_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                wifiApReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure {
            wifiApReceiverRegistered.set(false)
        }
    }

    private fun unregisterWifiApReceiver() {
        if (!wifiApReceiverRegistered.compareAndSet(true, false)) return
        runCatching { appContext.unregisterReceiver(wifiApReceiver) }
    }

    private fun registerCpDetachedReceiver() {
        if (!cpDetachedReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter(ACTION_CP_DEVICE_DETACHED)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                cpDetachedReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure {
            cpDetachedReceiverRegistered.set(false)
        }
    }

    private fun unregisterCpDetachedReceiver() {
        if (!cpDetachedReceiverRegistered.compareAndSet(true, false)) return
        runCatching { appContext.unregisterReceiver(cpDetachedReceiver) }
    }

    private fun runOnControl(block: () -> Unit) {
        if (!running.get()) return
        runCatching { controlExecutor.execute(block) }
    }

    private fun updateState(transform: Mg4PlayUiState.() -> Mg4PlayUiState) {
        val next = stateRef.updateAndGet { it.transform() }
        for (listener in stateListeners) {
            runCatching { listener(next) }
        }
    }

    companion object {
        private const val TAG = "MG4PlayCtrl"
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 720
        private const val RFCOMM_BOOTSTRAP_TIMEOUT_MS = 45_000L
        private const val RFCOMM_MID_WAIT_ARP_LOG_SECONDS = 10L
        private const val AA_YIELD_WAIT_NS = 1_500_000_000L
        private const val SOFTAP_WAIT_TIMEOUT_NS = 15_000_000_000L
        private const val SOFTAP_POLL_MS = 250L
        private const val USER_CONNECT_WINDOW_NS = 30_000_000_000L
        private const val SILENT_YIELD_WINDOW_NS = 15_000_000_000L
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val ACTION_CP_DEVICE_DETACHED = "com.allgo.carplay.service.CP_DEVICE_DETACHED"
        private const val WIRED_USB0_WAIT_MS = Iap2WiredControlClient.DEFAULT_USB0_WAIT_MS
        private const val WIRED_USB0_POLL_MS = 200L
        private const val WIRED_UP_FALLBACK_GRACE_MS = 1_200L
        private const val WIRED_DEV_OPEN_RETRIES = 10
        private const val WIRED_DEV_OPEN_RETRY_MS = 200L
        private const val WIRED_AVAILABLE_CURRENT_MA = 1_500
        internal const val WIRED_CARPLAY_USB_INTERFACE_NUMBER = 1
        internal const val DEFAULT_WIRELESS_SSID = "MG4Play"
        internal const val RUI_KEY_ACTION_RELEASE = 0
        internal const val RUI_KEY_ACTION_PRESS = 1
        internal const val RUI_KEY_ACTION_TAP = 2
        internal const val WILDCARD_BIND_LABEL = "[::]"
        private const val BONJOUR_NSD_KEY = "NSD"
        private const val BT_PROFILE_A2DP_SINK = 11
        private const val BT_PROFILE_HEADSET_CLIENT = 16
        private const val ANDROID_AUTO_BT_UUID = "4de17a00-52cb-11e6-bdf4-0800200c9a66"
        private val AUDIO_PROFILE_UUIDS = setOf(
            "0000111e-0000-1000-8000-00805f9b34fb", // HFP AG
            "0000111f-0000-1000-8000-00805f9b34fb", // HFP HF
            "0000110a-0000-1000-8000-00805f9b34fb", // A2DP Source
            "0000110b-0000-1000-8000-00805f9b34fb", // A2DP Sink
            "0000110d-0000-1000-8000-00805f9b34fb", // Advanced Audio
        )
        private val ANDROID_DEVICE_NAME_REGEX = Regex(
            """(?i)\b(android|pixel|samsung|galaxy|xiaomi|redmi|poco|oneplus|oppo|realme|vivo|huawei|honor|motorola|moto\s|xperia|fairphone|zenfone|nothing\s+phone)\b""",
        )

        /** Standard Apple iAP2 Bluetooth RFCOMM service UUID. */
        val IAP2_BLUETOOTH_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")

        private val stateRef = AtomicReference(Mg4PlayUiState())

        val currentState: Mg4PlayUiState
            get() = stateRef.get()

        @Volatile
        var activeController: Mg4PlayController? = null
            private set

        private val stateListeners = CopyOnWriteArrayList<(Mg4PlayUiState) -> Unit>()

        fun addStateListener(listener: (Mg4PlayUiState) -> Unit) {
            stateListeners.addIfAbsent(listener)
            listener(currentState)
        }

        fun removeStateListener(listener: (Mg4PlayUiState) -> Unit) {
            stateListeners.remove(listener)
        }

        @Volatile
        private var lastKnownSurfaceWidth: Int = 0

        @Volatile
        private var lastKnownSurfaceHeight: Int = 0

        fun updateSurfaceSize(width: Int, height: Int) {
            if (width >= 800 && height >= 480) {
                lastKnownSurfaceWidth = width
                lastKnownSurfaceHeight = height
            }
            activeController?.onSurfaceSizeChanged(width, height)
        }

        fun requestUserConnect() {
            activeController?.requestConnect(forceYieldAndroidAuto = true)
        }

        internal fun desiredAirPlayBindHosts(
            snap: Mg4WifiEndpointSnapshot?,
            wired: Mg4WiredInterface?,
            wirelessEnabled: Boolean,
        ): List<String> {
            val hosts = LinkedHashSet<String>()
            if (wirelessEnabled) {
                snap?.preferredBonjourHost?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            }
            wired?.ipv6Scoped?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            return hosts.toList()
        }

        /**
         * Selects per-interface Bonjour advertisement targets without running concurrent `ap0` and
         * `usb0` JmDNS instances (which collide on wildcard `[::]:5353` under RFC 6762).
         *
         * - While a wireless AirPlay session is already live, keep `ap0` and avoid probing `usb0`.
         * - Otherwise, when wired `usb0` is active, advertise ONLY `usb0` (suppressing `ap0` JmDNS).
         * - Otherwise, when wireless is enabled and `ap0` has a preferred host, advertise `ap0`.
         */
        internal fun desiredBonjourTargets(
            snap: Mg4WifiEndpointSnapshot?,
            wired: Mg4WiredInterface?,
            wirelessEnabled: Boolean,
            wirelessSessionActive: Boolean = false,
            deviceId: String = "",
        ): List<BonjourTarget> {
            val idSuffix = deviceId.trim()
            val apTarget = if (wirelessEnabled) {
                snap?.preferredBonjourHost?.trim()?.takeIf { it.isNotEmpty() }?.let { host ->
                    val iface = snap.interfaceName.trim().takeIf { it.isNotEmpty() }
                    BonjourTarget(key = "${iface ?: ""}|$host|$idSuffix", host = host, ifaceName = iface)
                }
            } else {
                null
            }
            val wiredTarget = wired?.ipv6Scoped?.trim()?.takeIf { it.isNotEmpty() }?.let { host ->
                val iface = wired.name.trim().takeIf { it.isNotEmpty() }
                BonjourTarget(key = "${iface ?: ""}|$host|$idSuffix", host = host, ifaceName = iface)
            }
            if (wiredTarget != null && !wirelessSessionActive) {
                return listOf(wiredTarget)
            }
            return listOfNotNull(apTarget)
        }

        /**
         * Diffs currently bound AirPlay `ServerSocket` labels against [desiredHosts] so untouched
         * interfaces stay bound without `ECONNREFUSED` glitches, while still tearing down wildcard
         * `[::]` before adding explicit binds (and vice versa) to avoid `EADDRINUSE`.
         */
        internal fun computeAirPlayBindDiff(
            currentLabels: Set<String>,
            desiredHosts: List<String>,
        ): BindDiff {
            val desiredLabels = if (desiredHosts.isEmpty()) {
                linkedSetOf(WILDCARD_BIND_LABEL)
            } else {
                desiredHosts.mapTo(LinkedHashSet()) { it }
            }
            val toRemove = currentLabels.filter { it !in desiredLabels }
            val toAdd = desiredLabels.filter { it !in currentLabels }
            return BindDiff(toRemove = toRemove, toAdd = toAdd)
        }

        internal fun isWiredIphonePhysicallyAttached(
            usbConfig: String = Mg4WiredUsbMonitor.readSystemProperty("sys.usb.config"),
            devNodeExists: Boolean = File(DevIpodOutDuplexStream.DEFAULT_DEVICE_PATH).exists(),
        ): Boolean = usbConfig.contains("carplay", ignoreCase = true) && devNodeExists

        internal fun isLikelyAndroidDevice(name: String?, uuids: Collection<String>): Boolean {
            if (uuids.any { it.trim().equals(ANDROID_AUTO_BT_UUID, ignoreCase = true) }) return true
            val clean = name?.trim().orEmpty()
            return clean.isNotEmpty() && ANDROID_DEVICE_NAME_REGEX.containsMatchIn(clean)
        }

        /**
         * Orders wireless CarPlay Bluetooth candidates with ACL-connected Apple devices first,
         * followed by disconnected bonded Apple devices. When no cached Apple UUID/name matches,
         * schedules `fetchUuidsWithSdp()` on connected non-Android devices and — ONLY on explicit
         * manual Connect ([allowManualFallback] = true) — allows connected non-Android HFP/A2DP
         * (or uncached-UUID) devices as fallback without ever poking Android devices automatically.
         */
        internal fun selectWirelessCandidates(
            bonded: List<BtCandidateInfo>,
            allowManualFallback: Boolean,
        ): BtCandidatePlan {
            val connectedApple = ArrayList<String>()
            val disconnectedApple = ArrayList<String>()
            val connectedUnknownNonAndroid = ArrayList<BtCandidateInfo>()

            for (info in bonded) {
                val isApple = ProjectionCoexistenceContract.isAppleBluetoothDevice(info.name, info.uuids)
                if (isApple) {
                    if (info.connected) connectedApple.add(info.address)
                    else disconnectedApple.add(info.address)
                } else if (info.connected && !isLikelyAndroidDevice(info.name, info.uuids)) {
                    connectedUnknownNonAndroid.add(info)
                }
            }

            if (connectedApple.isNotEmpty() || disconnectedApple.isNotEmpty()) {
                return BtCandidatePlan(
                    orderedAddresses = connectedApple + disconnectedApple,
                    sdpFetchAddresses = emptyList(),
                )
            }

            val sdpFetch = connectedUnknownNonAndroid.map { it.address }
            val fallback = if (allowManualFallback) {
                connectedUnknownNonAndroid
                    .filter { info ->
                        info.uuids.isEmpty() ||
                            info.uuids.any { it.trim().lowercase(Locale.ROOT) in AUDIO_PROFILE_UUIDS }
                    }
                    .map { it.address }
            } else {
                emptyList()
            }
            return BtCandidatePlan(orderedAddresses = fallback, sdpFetchAddresses = sdpFetch)
        }

        internal fun normalizeDisableBluetoothMac(
            requestedDeviceId: String,
            fallbackBtMacBytes: ByteArray?,
        ): String? {
            Mg4NetworkPolicy.normalizeUsableMac(requestedDeviceId)?.let { return it }
            return Mg4NetworkPolicy.formatUsableMac(fallbackBtMacBytes)
        }

        internal fun resolveWiredDeviceNode(rawNode: String?): String {
            val trimmed = rawNode?.trim().orEmpty()
            return if (trimmed.startsWith("/dev/") && !trimmed.contains("..")) {
                trimmed
            } else {
                DevIpodOutDuplexStream.DEFAULT_DEVICE_PATH
            }
        }

        internal fun appUrlForId(appId: Int): String = when (appId) {
            CarPlayService.APP_MUSIC -> "music:"
            CarPlayService.APP_MAPS -> "maps:"
            CarPlayService.APP_PHONE -> "mobilephone:"
            CarPlayService.APP_NOW_PLAYING -> "nowplaying:"
            else -> ""
        }

        internal fun sanitizeWirelessSsid(raw: String?): String? =
            raw?.takeIf { it.isNotBlank() && '\u0000' !in it }

        internal fun sanitizeDialNumber(raw: String): String? {
            val cleaned = raw.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
            return cleaned.takeIf { it.isNotEmpty() }
        }

        internal fun parseMacBytes(raw: String?): ByteArray? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().replace("-", ":").uppercase(Locale.ROOT)
            val parts = clean.split(":")
            if (parts.size != 6) return null
            return runCatching {
                ByteArray(6) { idx ->
                    val v = parts[idx].toInt(16)
                    require(v in 0..0xff)
                    v.toByte()
                }
            }.getOrNull()
        }
    }
}
