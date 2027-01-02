package com.mg4play.carplay.session

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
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
    private val deviceId = identityStore.loadOrCreateDeviceId()
    private val hwBtMac = identityStore.readLocalBluetoothMac()
    private val btMac = hwBtMac ?: deviceId
    private val btMacSource = if (hwBtMac != null) "hardware" else "deviceIdFallback"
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
    private val sessionLock = Any()
    private val surfaceLock = Any()
    private val nowPlayingLock = Any()
    private val stationRestoreLock = Any()
    private val wiredStartLock = Any()
    private val stationRestoreGen = AtomicLong(0L)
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

    private val activeSession = AtomicReference<AirPlaySession?>(null)
    private val activeMediaSink = AtomicReference<Mg4CarPlayMediaSink?>(null)
    private val activeRfcommStream = AtomicReference<AutoCloseable?>(null)
    private val activeIapTunnelSession = AtomicReference<AutoCloseable?>(null)
    private val activeWiredIapStream = AtomicReference<AutoCloseable?>(null)
    private val activeWiredIapSession = AtomicReference<AutoCloseable?>(null)
    private val currentSurface = AtomicReference<Surface?>(null)

    @Volatile private var surfaceWidth: Int = initialDisplaySize().first
    @Volatile private var surfaceHeight: Int = initialDisplaySize().second
    @Volatile private var carNightMode: Boolean = false
    @Volatile private var pendingPhoneName: String = ""
    @Volatile private var pendingPhoneBtMac: ByteArray? = null
    @Volatile private var wiredInterface: Mg4WiredInterface? = null
    @Volatile private var activeSessionWired: Boolean = false
    @Volatile private var wifiSnapshot: Mg4WifiEndpointSnapshot? = null
    @Volatile private var userConnectWindowUntilNs: Long = 0L
    @Volatile private var declaredClusterWidth: Int = 0
    @Volatile private var declaredClusterHeight: Int = 0
    @Volatile private var declaredForTile: Boolean = false

    private data class BoundAirPlayServer(
        val bindLabel: String,
        val server: ServerSocket,
        val acceptThread: Thread,
    )

    private val airPlayServers = ArrayList<BoundAirPlayServer>()
    private var lastAirPlayBindHosts: List<String>? = null
    private var wiredMonitor: Mg4WiredUsbMonitor? = null
    private var mirroringBridge: Mg4MirroringControlBridge? = null
    private var stationRestoreFuture: ScheduledFuture<*>? = null
    private val bonjourInstances = ArrayList<CarPlayBonjour>()
    private var lastBonjourHosts: List<String>? = null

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
    private val stationRestoreExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "mg4play-wifi-restore").apply { isDaemon = true }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
            if (!settings.wirelessEnabled || !settings.autoConnectOnBluetooth) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val name = safeDeviceName(device)
            val uuids = safeDeviceUuids(device)
            if (!ProjectionCoexistenceContract.isAppleBluetoothDevice(name, uuids)) return
            Mg4PlayLog.i(TAG, "Bonded Apple Bluetooth device connected; scheduling polite wireless CarPlay bootstrap")
            runOnControl {
                tryAutoConnectWireless(device, forceYieldAndroidAuto = false)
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
        runCatching { SaicMediaPlayer.connectProjection(appContext) }
        CarPlayProjectionTileService.attachController(appContext, settings, clusterStreamRouter)
        Mg4PlaySettingsActivity.onSettingsApplied = ::onSettingsChanged
        SaicCarAudioSource.onCarPlayFocusChange = { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> clusterMediaOverlay.onOtherAudioSource("audio focus loss")
                AudioManager.AUDIOFOCUS_GAIN -> clusterMediaOverlay.onPlaybackStarted()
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
        cancelPendingStationRestore()
        unregisterBluetoothReceiver()
        unregisterWifiApReceiver()
        unregisterCpDetachedReceiver()
        cancelWiredIap()
        mirroringBridge?.stop()
        mirroringBridge = null
        wiredMonitor?.stop()
        wiredMonitor = null
        closeBonjourInstances()
        stopAirPlayServer()
        teardownActiveSession(publishIdle = true, scheduleRestore = false, closeWiredIap = true)
        if (hotspotOwnedByUs.compareAndSet(true, false)) {
            runCatching { Mg4SoftApManager.disable(appContext) }
        }
        runCatching { Mg4SoftApManager.restorePausedStation(appContext) }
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
        stationRestoreExecutor.shutdownNow()
        updateState { Mg4PlayUiState(running = false) }
    }

    /** Triggered by `CarPlayActivity` button or `ICarPlayService.TX_START_SESSION`. */
    override fun requestConnect(forceYieldAndroidAuto: Boolean) {
        if (!running.get()) return
        if (forceYieldAndroidAuto) {
            userConnectWindowUntilNs = System.nanoTime() + USER_CONNECT_WINDOW_NS
        }
        Mg4PlayLog.i(TAG, "requestConnect(forceYieldAndroidAuto=$forceYieldAndroidAuto)")
        runOnControl {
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
            if (activeSession.get() != null) {
                Mg4PlayLog.i(TAG, "requestConnect: session already active, requesting keyframe")
                activeMediaSink.get()?.requestKeyFrame()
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
            ensureHotspotReadyAndRefresh()
            val appleDevice = findBondedAppleDevice()
            if (appleDevice != null) {
                Mg4PlayLog.i(TAG, "requestConnect: bonded Apple BT device found; launching wireless bootstrap")
                tryAutoConnectWireless(appleDevice, forceYieldAndroidAuto = true, hotspotPrepared = true)
            } else {
                Mg4PlayLog.i(TAG, "requestConnect: no bonded Apple BT device found; waiting on port $airPlayPort")
                updateState {
                    copy(
                        androidAutoActive = false,
                        statusDetail = "Waiting for iPhone on port $airPlayPort (Wi-Fi / USB)",
                    )
                }
                scheduleStationRestore()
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
        if (action != KeyEvent.ACTION_DOWN) return 0
        val session = activeSession.get() ?: return 0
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
        // Immediately release the coexistence lease so MG4Link never waits on thread joins,
        // then run blocking socket/decoder teardown off the main/Binder thread.
        Mg4PlayLog.i(TAG, "onStopSession requested")
        userConnectWindowUntilNs = 0L
        cancelWiredIap()
        Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
        updateState {
            copy(
                phase = ProjectionCoexistenceContract.PHASE_IDLE,
                videoActive = false,
                statusDetail = "Ready on port $airPlayPort",
            )
        }
        runCatching {
            teardownExecutor.execute {
                teardownActiveSession(publishIdle = true, closeWiredIap = true)
                // If MG4Play brought up the SoftAP, take it down so the iPhone leaves the AP
                // cleanly instead of spinning in a reconnect loop, then restore any paused Wi-Fi.
                if (hotspotOwnedByUs.compareAndSet(true, false)) {
                    runCatching { Mg4SoftApManager.disable(appContext) }
                }
                scheduleStationRestore()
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
                if (activeSession.get() == null && activeRfcommStream.get() == null && settings.wirelessEnabled) {
                    runOnControl {
                        if (activeSession.get() == null && Mg4SoftApManager.isEnabled(appContext) == true) {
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
        if (mediaPlaybackActive.get()) {
            CarPlayRuiBridge.setPlaybackActive(true)
            mediaBridgeProvider()?.playback(true, nowPlayingParser.current.elapsedSec)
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
        if (desiredHosts == lastAirPlayBindHosts && airPlayServers.isNotEmpty()) return
        // Always close previous wildcard [::] or explicit listeners before rebinding port 7001
        // so Linux dual-stack sockets do not fail with EADDRINUSE. Accepted client Sockets stay open.
        stopAirPlayServersLocked()

        var boundCount = 0
        for (host in desiredHosts) {
            if (bindOneAirPlayServerLocked(host)) {
                boundCount++
            }
        }
        if (desiredHosts.isEmpty() || boundCount == 0) {
            if (desiredHosts.isNotEmpty()) {
                Mg4PlayLog.w(
                    TAG,
                    "All explicit AirPlay binds failed for $desiredHosts; falling back to [::]:$airPlayPort",
                )
            }
            bindOneAirPlayServerLocked(null)
        }
        lastAirPlayBindHosts = if (desiredHosts.isEmpty() || boundCount == desiredHosts.size) {
            desiredHosts
        } else {
            null
        }
    }

    private fun bindOneAirPlayServerLocked(host: String?): Boolean {
        val bindLabel = host ?: "[::]"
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
        airPlayServers.add(BoundAirPlayServer(bindLabel, server, thread))
        Mg4PlayLog.i(TAG, "AirPlay TCP server listening on $bindLabel:$airPlayPort")
        return true
    }

    private fun stopAirPlayServersLocked() {
        val toClose = airPlayServers.toList()
        airPlayServers.clear()
        lastAirPlayBindHosts = null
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
        val withinUserWindow = System.nanoTime() <= userConnectWindowUntilNs
        if (wireless && !withinUserWindow && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Rejecting unsolicited wireless AirPlay connection while Android Auto holds lease")
            runCatching { socket.close() }
            updateState { copy(androidAutoActive = true) }
            return
        }

        synchronized(sessionLock) {
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            Mg4PlayLog.i(
                TAG,
                "Accepted incoming AirPlay connection (wireless=$wireless local=${socket.localAddress?.hostAddress})",
            )
            // Hold sessionLock across teardown + installation so neither a dying RFCOMM bootstrap
            // nor a previous session's onSessionEnded can clear the lease or destroy the new sink.
            // Preserve the live /dev/ipodout0 wired iAP2 session when accepting a wired AirPlay socket!
            teardownActiveSessionLocked(publishIdle = false, closeWiredIap = wireless)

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
                attachAirPlayIapTunnel(tunnelStream, mfi, config)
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
        config: AirPlayConfig,
    ): Boolean {
        if (!running.get()) return false
        val wiredIpv6 = wiredInterface?.ipv6Unscoped
            ?: wifiSnapshot?.ipv6Unscoped
            ?: "::1"
        val endpoint = Iap2WiredCarPlayEndpoint(
            ipv6Addresses = listOf(wiredIpv6),
            airPlayPort = config.port,
            publicKey = identity.publicKeyHex,
            sourceVersion = config.sourceVersion,
            deviceIdentifier = config.deviceId,
        )
        val identification = buildIap2Identification(wireless = null)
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
                    Iap2WiredControlClient(
                        session = iapSession,
                        mfi = Iap2MfiAuthenticationClient(mfi),
                    ).run(
                        identification = identification,
                        endpoint = endpoint,
                        availableCurrentMilliAmps = 2_400,
                        timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                        vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                        onIncoming = ::handleIap2IncomingFrame,
                        onProgress = { msg -> Mg4PlayLog.i(TAG, "iAP2-tunnel: $msg") },
                    )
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

        val nodePath = resolveWiredDeviceNode(device.node)
        startWiredUsbIap2(nodePath, onlyIfIdle = false)
    }

    private fun maybeAttachExistingWiredIphone() {
        if (!running.get()) return
        val usbConfig = Mg4WiredUsbMonitor.readSystemProperty("sys.usb.config")
        if (!usbConfig.contains("carplay", ignoreCase = true)) return
        val defaultNode = DevIpodOutDuplexStream.DEFAULT_DEVICE_PATH
        if (!File(defaultNode).exists()) return
        if (wiredIapActive.get() || activeWiredIapStream.get() != null || activeWiredIapSession.get() != null) {
            return
        }
        Mg4PlayLog.i(TAG, "Already-attached wired iPhone detected at startup (sys.usb.config='$usbConfig'); starting iAP2")
        startWiredUsbIap2(defaultNode, onlyIfIdle = true)
    }

    private fun cancelWiredIap() {
        synchronized(wiredStartLock) {
            wiredIapGen.incrementAndGet()
            wiredIapActive.set(false)
        }
    }

    private fun startWiredUsbIap2(nodePath: String, onlyIfIdle: Boolean) {
        val myGen = synchronized(wiredStartLock) {
            if (!running.get()) return
            if (
                onlyIfIdle &&
                (wiredIapActive.get() || activeWiredIapStream.get() != null || activeWiredIapSession.get() != null)
            ) {
                return
            }
            wiredIapActive.set(true)
            wiredIapGen.incrementAndGet()
        }
        if (!onlyIfIdle) closeWiredIapSession()
        runCatching {
            wiredIapExecutor.execute {
                try {
                    runWiredUsbIap2Session(myGen, nodePath)
                } finally {
                    synchronized(wiredStartLock) {
                        if (wiredIapGen.get() == myGen) {
                            wiredIapActive.set(false)
                        }
                    }
                }
            }
        }.onFailure { err ->
            synchronized(wiredStartLock) {
                if (wiredIapGen.get() == myGen) {
                    wiredIapActive.set(false)
                }
            }
            Mg4PlayLog.w(TAG, "Failed to schedule wired USB iAP2 worker: ${err.message}")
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

        // Open /dev/ipodout0 immediately so Identification + MFi Auth unblock iOS NCM carrier
        // bring-up instead of deadlocking waiting for usb0 IPv6 beforehand.
        val stream = openWiredIpodOutWithRetry(gen, nodePath) ?: return
        var iapSession: Iap2Session? = null
        try {
            val installed = synchronized(sessionLock) {
                if (!running.get() || wiredIapGen.get() != gen) {
                    false
                } else {
                    activeWiredIapStream.getAndSet(stream)?.let { runCatching { it.close() } }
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
                Iap2WiredControlClient(
                    session = session,
                    mfi = Iap2MfiAuthenticationClient(mfi),
                ).run(
                    identification = identification,
                    endpointProvider = { resolveWiredEndpointForCarPlay(gen, config) },
                    availableCurrentMilliAmps = WIRED_AVAILABLE_CURRENT_MA,
                    timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                    vehicleStatusProvider = if (settings.evTelemetryEnabled) evVehicleProvider else null,
                    onIncoming = ::handleIap2IncomingFrame,
                    onProgress = { msg -> Mg4PlayLog.i(TAG, "USB-iAP2: $msg") },
                )
            } finally {
                session.setFileTransferListener(null)
                fileTransfer.reset()
            }
        } catch (error: Exception) {
            if (running.get() && wiredIapGen.get() == gen) {
                Mg4PlayLog.w(TAG, "Wired USB iAP2 session stopped: ${error.message}")
            }
        } finally {
            if (iapSession != null) activeWiredIapSession.compareAndSet(iapSession, null)
            activeWiredIapStream.compareAndSet(stream, null)
            runCatching { iapSession?.close() }
            runCatching { stream.close() }
            resetIdleIfNoAirPlaySession()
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

    private fun openWiredIpodOutWithRetry(gen: Long, nodePath: String): DevIpodOutDuplexStream? {
        var lastError: Exception? = null
        for (attempt in 1..WIRED_DEV_OPEN_RETRIES) {
            if (!running.get() || wiredIapGen.get() != gen) return null
            try {
                return DevIpodOutDuplexStream.open(nodePath)
            } catch (err: Exception) {
                lastError = err
                if (attempt < WIRED_DEV_OPEN_RETRIES) {
                    try {
                        Thread.sleep(WIRED_DEV_OPEN_RETRY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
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
        activeWiredIapSession.getAndSet(null)?.let { runCatching { it.close() } }
        activeWiredIapStream.getAndSet(null)?.let { runCatching { it.close() } }
    }

    // ── Wireless Bluetooth RFCOMM iAP2 bootstrap ─────────────────────────────

    private fun tryAutoConnectWireless(
        device: BluetoothDevice,
        forceYieldAndroidAuto: Boolean,
        hotspotPrepared: Boolean = false,
    ) {
        if (!running.get() || activeSession.get() != null) return
        if (!forceYieldAndroidAuto && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Mg4PlayLog.i(TAG, "Yielding wireless CarPlay bootstrap because Android Auto holds lease")
            return
        }
        val mfi = mfiProvider() ?: run {
            Mg4PlayLog.w(TAG, "Wireless bootstrap aborted: MFi authenticator unavailable")
            return
        }
        if (!hotspotPrepared) {
            ensureHotspotReadyAndRefresh()
        }
        val snap = wifiSnapshot
        if (snap == null || !snap.isHotspotInterface || !snap.hasHotspotCredentials) {
            Mg4PlayLog.w(TAG, "Wireless bootstrap waiting: MG4 SoftAP interface or credentials not ready yet")
            updateState { copy(statusDetail = "Enable MG4 Wi-Fi hotspot for Wireless CarPlay") }
            scheduleStationRestore()
            return
        }
        val bssidBytes = snap.bssidBytes()
        Mg4PlayLog.i(
            TAG,
            "Wireless endpoint ready: iface=${snap.interfaceName} security=${snap.security} " +
                "channel=${snap.channel} bssidPresent=${bssidBytes != null} " +
                "ssidLen=${snap.ssid?.length ?: 0} pskLen=${snap.passphrase?.length ?: 0} " +
                "ips=${snap.advertisedIps} btMacSource=$btMacSource",
        )
        val config = buildAirPlayConfig(surfaceWidth, surfaceHeight)
        val endpoint = Iap2WirelessCarPlayEndpoint(
            ssid = snap.ssid!!,
            passphrase = snap.passphrase.orEmpty(),
            channel = snap.channel,
            security = snap.security,
            ipAddresses = snap.advertisedIps,
            airPlayPort = config.port,
            deviceIdentifier = config.deviceId,
            publicKey = identity.publicKeyHex,
            sourceVersion = config.sourceVersion,
            bssid = bssidBytes,
        )
        val identification = buildIap2Identification(
            wireless = Iap2WirelessIdentification(bluetoothMac = btMac, ssid = snap.ssid),
        )

        runCatching {
            rfcommExecutor.execute {
                runWirelessRfcommSession(device, mfi, identification, endpoint)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runWirelessRfcommSession(
        device: BluetoothDevice,
        mfi: MfiAuthenticator,
        identification: Iap2IdentificationConfig,
        endpoint: Iap2WirelessCarPlayEndpoint,
    ) {
        if (!running.get()) return
        if (!hasBluetoothConnectPermission()) {
            Mg4PlayLog.w(TAG, "Wireless BT iAP2 skipped: missing BLUETOOTH_CONNECT permission")
            return
        }
        synchronized(sessionLock) {
            if (activeSession.get() != null) return
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_CONNECTING,
                    wireless = true,
                    statusDetail = "Bluetooth iAP2 bootstrap…",
                )
            }
        }

        val socket = try {
            device.createInsecureRfcommSocketToServiceRecord(IAP2_BLUETOOTH_UUID)
        } catch (error: Exception) {
            Mg4PlayLog.w(TAG, "RFCOMM socket creation failed: ${error.message}")
            resetIdleIfNoAirPlaySession()
            return
        }

        var duplex: BluetoothRfcommDuplexStream? = null
        var iapSession: Iap2Session? = null
        val rfcommDone = AtomicBoolean(false)
        var midWaitArpFuture: ScheduledFuture<*>? = null
        try {
            Mg4PlayLog.i(TAG, "Connecting wireless BT iAP2 RFCOMM socket")
            socket.connect()
            duplex = BluetoothRfcommDuplexStream(socket)
            synchronized(sessionLock) {
                if (!running.get() || activeSession.get() != null) return
                activeRfcommStream.getAndSet(duplex)?.let { runCatching { it.close() } }
            }

            if (!stationRestoreExecutor.isShutdown) {
                midWaitArpFuture = runCatching {
                    stationRestoreExecutor.schedule(
                        {
                            if (running.get() && !rfcommDone.get() && activeSession.get() == null) {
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
                    endpoint = endpoint,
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
            if (running.get()) {
                Mg4PlayLog.w(TAG, "Wireless BT iAP2 session ended: ${error.message}")
            }
        } finally {
            rfcommDone.set(true)
            midWaitArpFuture?.cancel(false)
            if (running.get() && activeSession.get() == null) {
                Mg4PlayLog.i(
                    TAG,
                    "Wireless BT iAP2 exited without AirPlay session (arpClientConnected=${CarHotspotStatus.hasConnectedClient()})",
                )
            }
            if (duplex != null) activeRfcommStream.compareAndSet(duplex, null)
            runCatching { iapSession?.close() }
            runCatching { duplex?.close() }
            runCatching { socket.close() }
            resetIdleIfNoAirPlaySession()
        }
    }

    private fun resetIdleIfNoAirPlaySession() {
        val becameIdle = synchronized(sessionLock) {
            if (
                activeSession.get() != null ||
                activeRfcommStream.get() != null ||
                activeWiredIapStream.get() != null
            ) {
                return@synchronized false
            }
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_IDLE,
                    statusDetail = "Ready on port $airPlayPort",
                )
            }
            true
        }
        if (becameIdle) {
            scheduleStationRestore()
        }
    }

    // ── iAP2 NowPlaying, File Transfer artwork & RUI bridge ──────────────────

    private fun handleIap2IncomingFrame(frame: Iap2Frame) {
        synchronized(nowPlayingLock) {
            val delta = nowPlayingParser.accept(frame) ?: return
            val state = delta.state
            if (delta.metadataChanged) {
                val rawArt = state.artworkTransferId?.let { artworkStore.get(it) }
                publishNowPlayingMetadata(state, rawArt)
                clusterMediaOverlay.onMetadata(
                    title = state.title,
                    album = state.album,
                    artist = state.artist,
                    coverBytes = rawArt,
                    durationMs = state.durationMs,
                )
            }
            if (delta.playbackChanged) {
                CarPlayRuiBridge.setPlaybackActive(state.playing)
                mediaBridgeProvider()?.playback(state.playing, state.elapsedSec)
                clusterMediaOverlay.onStatus(state.playing, state.elapsedSec.toLong())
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
                clusterMediaOverlay.onArtwork(rawBytes)
            }
        }
    }

    private fun handleIap2ArtworkCleared(transferId: Int) {
        synchronized(nowPlayingLock) {
            artworkStore.remove(transferId)
            val state = nowPlayingParser.current
            if (state.artworkTransferId == transferId) {
                publishNowPlayingMetadata(state, null)
                clusterMediaOverlay.onArtwork(null)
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
            runOnControl { refreshNetworkAndBonjour() }
        }
        wiredMonitor = monitor
        monitor.start()
    }

    /**
     * Applies MG4Link-equivalent single-radio MT6630 precautions (pausing car Wi-Fi station `wlan0`
     * first, forcing 5 GHz band + UNII-1 channel 36–48, restarting a 2.4 GHz AP once before
     * connecting) and waits up to 15 s for `ap0` IPv4/IPv6 + credentials.
     */
    private fun ensureHotspotReadyAndRefresh() {
        cancelPendingStationRestore()
        val wasAlreadyEnabled = Mg4SoftApManager.isEnabled(appContext) == true
        val ready = Mg4SoftApManager.ensure5GhzReady(appContext, pauseStation = true)
        if (ready && !wasAlreadyEnabled) {
            hotspotOwnedByUs.set(true)
        }
        val deadline = System.nanoTime() + SOFTAP_WAIT_TIMEOUT_NS
        while (running.get()) {
            refreshNetworkAndBonjour()
            val snap = wifiSnapshot
            if (snap != null && snap.isHotspotInterface && snap.hasHotspotCredentials) return
            if (System.nanoTime() >= deadline) return
            try {
                Thread.sleep(SOFTAP_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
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
        val delaySec = settings.stationRestoreDelaySeconds.toLong().coerceAtLeast(1L)
        val myGen = stationRestoreGen.incrementAndGet()
        synchronized(stationRestoreLock) {
            stationRestoreFuture?.cancel(false)
            if (stationRestoreExecutor.isShutdown) return
            stationRestoreFuture = runCatching {
                stationRestoreExecutor.schedule({
                    if (!running.get() || stationRestoreGen.get() != myGen) return@schedule
                    if (activeSession.get() != null || activeRfcommStream.get() != null) return@schedule
                    if (hotspotOwnedByUs.compareAndSet(true, false)) {
                        runCatching { Mg4SoftApManager.disable(appContext) }
                    }
                    if (!running.get() || stationRestoreGen.get() != myGen) return@schedule
                    runCatching { Mg4SoftApManager.restorePausedStation(appContext) }
                    if (
                        running.get() &&
                        stationRestoreGen.get() == myGen &&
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
        val wired = synchronized(lifecycleLock) {
            if (!running.get()) return
            wifiSnapshot = snap
            val currentWired = wiredInterface

            // Bind AirPlay TCP ServerSocket AND advertise ONE JmDNS instance per physical
            // interface (primary Wi-Fi family when wireless CarPlay is enabled + wired usb0) so
            // Android 9 SoftAP never drops packets arriving against a wildcard [::] socket.
            val bindHosts = desiredAirPlayBindHosts(snap, currentWired, settings.wirelessEnabled)
            rebindAirPlayServersLocked(bindHosts)
            rebuildBonjourIfChangedLocked(bindHosts)
            currentWired
        }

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

    private fun rebuildBonjourIfChangedLocked(interfaceHosts: List<String>) {
        if (!running.get()) return
        if (interfaceHosts == lastBonjourHosts && bonjourInstances.isNotEmpty()) return
        closeBonjourInstancesLocked()
        lastBonjourHosts = interfaceHosts

        val config = buildAirPlayConfig(surfaceWidth, surfaceHeight)
        if (interfaceHosts.isEmpty()) {
            runCatching {
                val nsd = CarPlayBonjour(
                    context = appContext,
                    config = config,
                    identity = identity,
                    useInterfaceMdns = false,
                    onEvent = { ev -> Mg4PlayLog.i(TAG, "Bonjour(NSD): ${ev.diagnosticSummary()}") },
                )
                try {
                    nsd.start()
                    bonjourInstances.add(nsd)
                } catch (err: Exception) {
                    runCatching { nsd.close() }
                    throw err
                }
            }.onFailure { err ->
                Mg4PlayLog.w(TAG, "Bonjour NSD start failed: ${err.message}")
            }
            return
        }

        for (host in interfaceHosts) {
            runCatching {
                val instance = CarPlayBonjour(
                    context = appContext,
                    config = config,
                    identity = identity,
                    advertisedHost = host,
                    useInterfaceMdns = true,
                    onEvent = { ev -> Mg4PlayLog.i(TAG, "Bonjour($host): ${ev.diagnosticSummary()}") },
                )
                try {
                    instance.start()
                    bonjourInstances.add(instance)
                    Mg4PlayLog.i(TAG, "Bonjour advertising _airplay._tcp on $host:$airPlayPort")
                } catch (err: Exception) {
                    runCatching { instance.close() }
                    throw err
                }
            }.onFailure { err ->
                Mg4PlayLog.w(TAG, "Bonjour($host) failed: ${err.message}")
            }
        }
    }

    private fun closeBonjourInstances() {
        synchronized(lifecycleLock) {
            closeBonjourInstancesLocked()
        }
    }

    private fun closeBonjourInstancesLocked() {
        val toClose = bonjourInstances.toList()
        bonjourInstances.clear()
        lastBonjourHosts = null
        toClose.forEach { runCatching { it.close() } }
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
        activeRfcommStream.getAndSet(null)?.let { runCatching { it.close() } }
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
        if (closeWiredIap) {
            cancelWiredIap()
            closeWiredIapSession()
        }
        activeSession.getAndSet(null)?.let { runCatching { it.close() } }
        cleanupSessionResourcesLocked(publishIdle, scheduleRestore)
    }

    private fun cleanupSessionResourcesLocked(publishIdle: Boolean, scheduleRestore: Boolean = true) {
        activeSessionWired = false
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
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
            if (scheduleRestore) {
                scheduleStationRestore()
            }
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

    private fun buildAirPlayConfig(
        width: Int,
        height: Int,
        clusterConfig: AirPlayDisplayConfig? = resolveClusterDisplayConfig().config,
    ): AirPlayConfig {
        val safeW = width.coerceIn(800, 1920)
        val safeH = height.coerceIn(480, 1080)
        val widthMm = settings.uiSize.widthMillimeters
        return AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = deviceId,
            btMac = btMac,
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
        )
    }

    private fun buildIap2Identification(wireless: Iap2WirelessIdentification?): Iap2IdentificationConfig =
        Iap2IdentificationConfig(
            name = "MG4Play",
            modelIdentifier = "MG4Play",
            manufacturer = "MG",
            serialNumber = "MG4PLAY-${deviceId.replace(":", "")}",
            firmwareVersion = BuildConfig.VERSION_NAME,
            hardwareVersion = "MT2712",
            carPlayUsbInterfaceNumber = 0,
            language = Locale.getDefault().language.ifBlank { "en" },
            externalAccessoryProtocol = "com.mg4play.carplay",
            wireless = wireless,
            vehicleStatusEnabled = settings.evTelemetryEnabled,
            chargingConnectors = EvChargingConnectors.CCS2_TYPE2,
        )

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
    private fun findBondedAppleDevice(): BluetoothDevice? {
        if (!hasBluetoothConnectPermission()) return null
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = bm?.adapter ?: return null
        return runCatching {
            adapter.bondedDevices?.firstOrNull { device ->
                ProjectionCoexistenceContract.isAppleBluetoothDevice(
                    safeDeviceName(device),
                    safeDeviceUuids(device),
                )
            }
        }.getOrNull()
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
        val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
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
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val ACTION_CP_DEVICE_DETACHED = "com.allgo.carplay.service.CP_DEVICE_DETACHED"
        private const val WIRED_USB0_WAIT_MS = 5_000L
        private const val WIRED_USB0_POLL_MS = 200L
        private const val WIRED_UP_FALLBACK_GRACE_MS = 1_200L
        private const val WIRED_DEV_OPEN_RETRIES = 10
        private const val WIRED_DEV_OPEN_RETRY_MS = 200L
        private const val WIRED_AVAILABLE_CURRENT_MA = 1_500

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
