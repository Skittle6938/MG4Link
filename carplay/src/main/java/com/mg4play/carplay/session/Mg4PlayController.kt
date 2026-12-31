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
import android.os.Build
import android.util.Log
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
import com.evsuite.hardware.saic.SaicMediaPlayer
import com.mg4play.carplay.AllgoCarPlayMediaBridge
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.Mg4PlaySessionState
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
import com.mg4play.carplay.protocol.airplay.CarPlayMediaButton
import com.mg4play.carplay.protocol.airplay.CarPlayMediaEngine
import com.mg4play.carplay.protocol.airplay.CarPlaySize
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame
import com.mg4play.carplay.protocol.network.CarPlayBonjour
import com.mg4play.carplay.protocol.network.diagnosticSummary
import com.mg4play.carplay.protocol.transport.BlockingDuplexByteStream
import com.mg4play.carplay.protocol.transport.BluetoothRfcommDuplexStream
import com.mg4play.carplay.protocol.transport.EvChargingConnectors
import com.mg4play.carplay.protocol.transport.Iap2IdentificationConfig
import com.mg4play.carplay.protocol.transport.Iap2MfiAuthenticationClient
import com.mg4play.carplay.protocol.transport.Iap2WiredCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WiredControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WirelessControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessIdentification
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
    private val identityStore = Mg4IdentityStore(appContext)
    private val identity = identityStore.loadOrCreateIdentity()
    private val pairingStore = identityStore.createPairingStore()
    private val deviceId = identityStore.loadOrCreateDeviceId()
    private val btMac = identityStore.readLocalBluetoothMac() ?: deviceId
    private val evVehicleProvider = Mg4EvVehicleProvider()
    private val nowPlayingParser = Mg4NowPlayingParser()

    private val lifecycleLock = Any()
    private val sessionLock = Any()
    private val surfaceLock = Any()
    private val running = AtomicBoolean(false)
    private val siriActive = AtomicBoolean(false)
    private val mediaPlaybackActive = AtomicBoolean(false)
    private val touchDisabled = AtomicBoolean(false)
    private val btReceiverRegistered = AtomicBoolean(false)
    private val wifiApReceiverRegistered = AtomicBoolean(false)

    private val activeSession = AtomicReference<AirPlaySession?>(null)
    private val activeMediaSink = AtomicReference<Mg4CarPlayMediaSink?>(null)
    private val activeRfcommStream = AtomicReference<AutoCloseable?>(null)
    private val activeIapTunnelSession = AtomicReference<AutoCloseable?>(null)
    private val currentSurface = AtomicReference<Surface?>(null)

    @Volatile private var surfaceWidth: Int = initialDisplaySize().first
    @Volatile private var surfaceHeight: Int = initialDisplaySize().second
    @Volatile private var nightMode: Boolean = false
    @Volatile private var pendingPhoneName: String = ""
    @Volatile private var pendingPhoneBtMac: ByteArray? = null
    @Volatile private var wiredInterface: Mg4WiredInterface? = null
    @Volatile private var wifiSnapshot: Mg4WifiEndpointSnapshot? = null
    @Volatile private var userConnectWindowUntilNs: Long = 0L

    private var airPlayServer: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var wiredMonitor: Mg4WiredUsbMonitor? = null
    private val bonjourInstances = ArrayList<CarPlayBonjour>()
    private var lastBonjourHosts: List<String>? = null

    private val controlExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-control").apply { isDaemon = true }
    }
    private val rfcommExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-rfcomm").apply { isDaemon = true }
    }
    private val iapTunnelExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-iap-tunnel").apply { isDaemon = true }
    }
    private val teardownExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-teardown").apply { isDaemon = true }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val name = safeDeviceName(device)
            val uuids = safeDeviceUuids(device)
            if (!ProjectionCoexistenceContract.isAppleBluetoothDevice(name, uuids)) return
            Log.i(TAG, "Bonded Apple Bluetooth device connected; scheduling polite wireless CarPlay bootstrap")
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
                Log.i(TAG, "SoftAP state changed (state=$state); refreshing CarPlay network & Bonjour")
                runOnControl { refreshNetworkAndBonjour() }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        activeController = this
        runCatching { SaicMediaPlayer.connectProjection(appContext) }
        registerBluetoothReceiver()
        registerWifiApReceiver()
        startAirPlayServer()
        startWiredUsbMonitor()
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
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (activeController === this) activeController = null
        unregisterBluetoothReceiver()
        unregisterWifiApReceiver()
        wiredMonitor?.stop()
        wiredMonitor = null
        closeBonjourInstances()
        stopAirPlayServer()
        teardownActiveSession(publishIdle = true)
        synchronized(surfaceLock) {
            currentSurface.getAndSet(null)?.let { runCatching { it.release() } }
        }
        controlExecutor.shutdownNow()
        rfcommExecutor.shutdownNow()
        iapTunnelExecutor.shutdownNow()
        teardownExecutor.shutdownNow()
        updateState { Mg4PlayUiState(running = false) }
    }

    /** Triggered by `USB_DEVICE_ATTACHED` (`0x05AC`) in [CarPlayActivity]. */
    fun onUsbDeviceAttached() {
        if (!running.get()) return
        runOnControl {
            wiredMonitor?.checkNow()
            refreshNetworkAndBonjour()
        }
    }

    /** Triggered by `CarPlayActivity` button or `ICarPlayService.TX_START_SESSION`. */
    override fun requestConnect(forceYieldAndroidAuto: Boolean) {
        if (!running.get()) return
        if (forceYieldAndroidAuto) {
            userConnectWindowUntilNs = System.nanoTime() + USER_CONNECT_WINDOW_NS
        }
        runOnControl {
            val aaActive = Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)
            if (aaActive && !forceYieldAndroidAuto) {
                Log.i(TAG, "Android Auto is active; skipping automatic CarPlay connect")
                updateState { copy(androidAutoActive = true, statusDetail = "Android Auto active") }
                return@runOnControl
            }
            if (aaActive && forceYieldAndroidAuto) {
                Log.i(TAG, "Driver requested CarPlay: asking MG4Link to yield cleanly")
                updateState { copy(statusDetail = "Switching from Android Auto…") }
                Mg4PlaySessionState.requestAndroidAutoYield(appContext)
                waitForAndroidAutoRelease()
            }
            if (activeSession.get() != null) {
                activeMediaSink.get()?.requestKeyFrame()
                return@runOnControl
            }
            ensureHotspotReadyAndRefresh()
            val appleDevice = findBondedAppleDevice()
            if (appleDevice != null) {
                tryAutoConnectWireless(appleDevice, forceYieldAndroidAuto = true, hotspotPrepared = true)
            } else {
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
        userConnectWindowUntilNs = 0L
        Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
        updateState {
            copy(
                phase = ProjectionCoexistenceContract.PHASE_IDLE,
                videoActive = false,
                statusDetail = "Ready on port $airPlayPort",
            )
        }
        runCatching {
            teardownExecutor.execute { teardownActiveSession(publishIdle = true) }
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
        this.nightMode = nightMode
        activeSession.get()?.setNightMode(nightMode)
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
        val wireless = !isWiredSession(session)
        Log.i(TAG, "CarPlay AirPlay session active (wireless=$wireless)")
        session.setNightMode(nightMode)
        Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_CONNECTED, wireless = wireless)
        CarPlayRuiBridge.startSession(
            phoneName = pendingPhoneName,
            bluetoothMac = pendingPhoneBtMac,
            wireless = wireless,
        )
        mediaBridgeProvider()?.sessionStarted()
        if (mediaPlaybackActive.get()) {
            CarPlayRuiBridge.setPlaybackActive(true)
            mediaBridgeProvider()?.playback(true, nowPlayingParser.current.elapsedSec)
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
        Log.i(TAG, "iPhone requested OEM MG4 UI")
        CarPlayRuiBridge.notifyNativeUiLaunch(1)
    }

    override fun onSessionEnded(session: AirPlaySession) {
        synchronized(sessionLock) {
            if (!activeSession.compareAndSet(session, null)) return
            Log.i(TAG, "CarPlay AirPlay session ended")
            cleanupSessionResourcesLocked(publishIdle = true)
        }
    }

    // ── AirPlay TCP server (dual-stack :: port 7001) ─────────────────────────

    private fun startAirPlayServer() {
        synchronized(lifecycleLock) {
            if (airPlayServer != null) return
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("::"), airPlayPort))
                }
            } catch (error: Exception) {
                Log.e(TAG, "Failed to bind AirPlay TCP server on port $airPlayPort: ${error.message}")
                return
            }
            airPlayServer = server
            acceptThread = Thread({ acceptAirPlayLoop(server) }, "mg4play-airplay-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "AirPlay dual-stack server listening on [::]:$airPlayPort")
        }
    }

    private fun stopAirPlayServer() {
        synchronized(lifecycleLock) {
            val server = airPlayServer
            airPlayServer = null
            runCatching { server?.close() }
            acceptThread?.interrupt()
            acceptThread = null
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
            Log.w(TAG, "Rejecting AirPlay connection: MFi authenticator unavailable")
            runCatching { socket.close() }
            return
        }

        val wireless = !isWiredSocket(socket)
        val withinUserWindow = System.nanoTime() <= userConnectWindowUntilNs
        if (wireless && !withinUserWindow && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Log.i(TAG, "Rejecting unsolicited wireless AirPlay connection while Android Auto holds lease")
            runCatching { socket.close() }
            updateState { copy(androidAutoActive = true) }
            return
        }

        synchronized(sessionLock) {
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            // Hold sessionLock across teardown + installation so neither a dying RFCOMM bootstrap
            // nor a previous session's onSessionEnded can clear the lease or destroy the new sink.
            teardownActiveSessionLocked(publishIdle = false)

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
            val config = buildAirPlayConfig(width, height)

            val mediaSink = Mg4CarPlayMediaSink(
                context = appContext,
                defaultWidth = width,
                defaultHeight = height,
                onFirstFrameRendered = { streamType ->
                    if (streamType == Mg4CarPlayMediaSink.STREAM_TYPE_MAIN_SCREEN) {
                        updateState { copy(videoActive = true) }
                    }
                },
                onMediaPlaybackChanged = { playing ->
                    mediaPlaybackActive.set(playing)
                    CarPlayRuiBridge.setPlaybackActive(playing)
                    val elapsedSec = if (playing) nowPlayingParser.current.elapsedSec else 0
                    mediaBridgeProvider()?.playback(playing, elapsedSec)
                },
                onPhoneCallChanged = { inCall ->
                    CarPlayRuiBridge.setPhoneCallActive(inCall)
                },
                onSiriActiveChanged = { active ->
                    siriActive.set(active)
                },
                onDiagnostic = { msg ->
                    Log.i(TAG, msg)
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
                try {
                    Iap2WiredControlClient(
                        session = iapSession,
                        mfi = Iap2MfiAuthenticationClient(mfi),
                    ).run(
                        identification = identification,
                        endpoint = endpoint,
                        availableCurrentMilliAmps = 2_400,
                        timeoutMillis = Iap2WiredControlClient.NO_TIMEOUT_MILLIS,
                        vehicleStatusProvider = evVehicleProvider,
                        onIncoming = ::handleIap2IncomingFrame,
                        onProgress = { msg -> Log.i(TAG, "iAP2-tunnel: $msg") },
                    )
                } catch (error: Exception) {
                    if (running.get()) Log.w(TAG, "iAP2 AirPlay tunnel stopped: ${error.message}")
                } finally {
                    activeIapTunnelSession.compareAndSet(iapSession, null)
                    runCatching { iapSession.close() }
                }
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule iAP2 tunnel worker: ${err.message}")
        }.getOrDefault(false)
    }

    // ── Wireless Bluetooth RFCOMM iAP2 bootstrap ─────────────────────────────

    private fun tryAutoConnectWireless(
        device: BluetoothDevice,
        forceYieldAndroidAuto: Boolean,
        hotspotPrepared: Boolean = false,
    ) {
        if (!running.get() || activeSession.get() != null) return
        if (!forceYieldAndroidAuto && Mg4PlaySessionState.isAndroidAutoPeerActive(appContext)) {
            Log.i(TAG, "Yielding wireless CarPlay bootstrap because Android Auto holds lease")
            return
        }
        val mfi = mfiProvider() ?: run {
            Log.w(TAG, "Wireless bootstrap aborted: MFi authenticator unavailable")
            return
        }
        if (!hotspotPrepared) {
            ensureHotspotReadyAndRefresh()
        }
        val snap = wifiSnapshot
        if (snap == null || !snap.isHotspotInterface || !snap.hasHotspotCredentials) {
            Log.w(TAG, "Wireless bootstrap waiting: MG4 SoftAP interface or credentials not ready yet")
            updateState { copy(statusDetail = "Enable MG4 Wi-Fi hotspot for Wireless CarPlay") }
            return
        }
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
        if (!running.get() || !hasBluetoothConnectPermission()) return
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
            Log.w(TAG, "RFCOMM socket creation failed: ${error.message}")
            resetIdleIfNoAirPlaySession()
            return
        }

        var duplex: BluetoothRfcommDuplexStream? = null
        var iapSession: Iap2Session? = null
        try {
            socket.connect()
            duplex = BluetoothRfcommDuplexStream(socket)
            synchronized(sessionLock) {
                if (!running.get() || activeSession.get() != null) return
                activeRfcommStream.getAndSet(duplex)?.let { runCatching { it.close() } }
            }

            iapSession = Iap2Session.openWireless(duplex, traceContext = "bt-wireless")
            Iap2WirelessControlClient(
                session = iapSession,
                mfi = Iap2MfiAuthenticationClient(mfi),
            ).run(
                identification = identification,
                endpoint = endpoint,
                timeoutMillis = RFCOMM_BOOTSTRAP_TIMEOUT_MS,
                vehicleStatusProvider = evVehicleProvider,
                onIncoming = ::handleIap2IncomingFrame,
                onProgress = { msg -> Log.i(TAG, "BT-iAP2: $msg") },
            )
        } catch (error: Exception) {
            if (running.get()) {
                Log.w(TAG, "Wireless BT iAP2 session ended: ${error.message}")
            }
        } finally {
            if (duplex != null) activeRfcommStream.compareAndSet(duplex, null)
            runCatching { iapSession?.close() }
            runCatching { duplex?.close() }
            runCatching { socket.close() }
            resetIdleIfNoAirPlaySession()
        }
    }

    private fun resetIdleIfNoAirPlaySession() {
        synchronized(sessionLock) {
            if (activeSession.get() != null || activeRfcommStream.get() != null) return
            Mg4PlaySessionState.publish(appContext, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
            updateState {
                copy(
                    phase = ProjectionCoexistenceContract.PHASE_IDLE,
                    statusDetail = "Ready on port $airPlayPort",
                )
            }
        }
    }

    // ── iAP2 NowPlaying & RUI bridge ─────────────────────────────────────────

    private fun handleIap2IncomingFrame(frame: Iap2Frame) {
        val delta = nowPlayingParser.accept(frame) ?: return
        val state = delta.state
        if (delta.metadataChanged) {
            mediaBridgeProvider()?.metadata(
                title = state.title,
                artist = state.artist,
                album = state.album,
                art = null,
                durationMs = state.durationMs,
            )
        }
        if (delta.playbackChanged) {
            CarPlayRuiBridge.setPlaybackActive(state.playing)
            mediaBridgeProvider()?.playback(state.playing, state.elapsedSec)
        }
    }

    // ── Wired usb0, SoftAP readiness & Bonjour ───────────────────────────────

    private fun startWiredUsbMonitor() {
        val monitor = Mg4WiredUsbMonitor { iface ->
            wiredInterface = iface
            runOnControl { refreshNetworkAndBonjour() }
        }
        wiredMonitor = monitor
        monitor.start()
    }

    /** Enables MG4's saved SoftAP if needed and waits up to 7.5 s for `ap0` IPv4/IPv6 + credentials. */
    private fun ensureHotspotReadyAndRefresh() {
        if (Mg4SoftApManager.isEnabled(appContext) != true) {
            Mg4SoftApManager.ensureEnabled(appContext)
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

    private fun refreshNetworkAndBonjour() {
        if (!running.get()) return
        val generation = runCatching { FirmwareInfo.getGeneration() }.getOrDefault(FirmwareInfo.Gen.UNKNOWN)
        val snap = Mg4SoftApManager.readSnapshot(appContext, generation)
        wifiSnapshot = snap
        val wired = wiredInterface

        // Advertise ONE JmDNS instance per physical interface (primary Wi-Fi family + wired usb0)
        // so two JmDNS instances never self-collide with the same hostname/service on ap0.
        val hosts = LinkedHashSet<String>()
        snap?.preferredBonjourHost?.let { hosts.add(it) }
        wired?.ipv6Scoped?.let { hosts.add(it) }

        rebuildBonjourIfChanged(hosts.toList())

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

    private fun rebuildBonjourIfChanged(interfaceHosts: List<String>) {
        synchronized(lifecycleLock) {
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
                        onEvent = { ev -> Log.i(TAG, "Bonjour(NSD): ${ev.diagnosticSummary()}") },
                    )
                    try {
                        nsd.start()
                        bonjourInstances.add(nsd)
                    } catch (err: Exception) {
                        runCatching { nsd.close() }
                        throw err
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Bonjour NSD start failed: ${err.message}")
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
                        onEvent = { ev -> Log.i(TAG, "Bonjour($host): ${ev.diagnosticSummary()}") },
                    )
                    try {
                        instance.start()
                        bonjourInstances.add(instance)
                        Log.i(TAG, "Bonjour advertising _airplay._tcp on $host:$airPlayPort")
                    } catch (err: Exception) {
                        runCatching { instance.close() }
                        throw err
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Bonjour($host) failed: ${err.message}")
                }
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

    private fun teardownActiveSession(publishIdle: Boolean) {
        synchronized(sessionLock) {
            teardownActiveSessionLocked(publishIdle)
        }
    }

    private fun teardownActiveSessionLocked(publishIdle: Boolean) {
        activeRfcommStream.getAndSet(null)?.let { runCatching { it.close() } }
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
        activeSession.getAndSet(null)?.let { runCatching { it.close() } }
        cleanupSessionResourcesLocked(publishIdle)
    }

    private fun cleanupSessionResourcesLocked(publishIdle: Boolean) {
        activeIapTunnelSession.getAndSet(null)?.let { runCatching { it.close() } }
        val sink = synchronized(surfaceLock) {
            activeMediaSink.getAndSet(null)
        }
        sink?.let { runCatching { it.close() } }
        nowPlayingParser.reset()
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
        }
    }

    private fun runMfiSelfCheck() {
        val mfi = mfiProvider() as? Mg4MfiSocketAuthenticator ?: return
        val result = runCatching { mfi.selfCheck() }.getOrElse { err ->
            MfiSelfCheckResult(ok = false, error = err.message ?: err.javaClass.simpleName)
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

    private fun buildAirPlayConfig(width: Int, height: Int): AirPlayConfig {
        val safeW = width.coerceIn(800, 1920)
        val safeH = height.coerceIn(480, 1080)
        // Report 300 mm reference width (CarPlaySize.DEFAULT) so iOS renders crisp, finely-scaled
        // Retina controls on MG4's native 1920x720 (1:1 pixels, 300x112 mm) and 1920x1080 screens.
        val widthMm = CarPlaySize.DEFAULT.widthMillimeters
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
            port = airPlayPort,
            entertainmentSampleRate = 48_000,
            hevc = false,
            microphone = true,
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
            vehicleStatusEnabled = true,
            chargingConnectors = EvChargingConnectors.CCS2_TYPE2,
        )

    private fun isWiredSession(session: AirPlaySession): Boolean {
        val local = session.localAddress ?: return false
        val wired = wiredInterface ?: return false
        return local is Inet6Address &&
            local.hostAddress?.substringBefore('%').equals(wired.ipv6Unscoped, ignoreCase = true)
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
        private const val AA_YIELD_WAIT_NS = 1_500_000_000L
        private const val SOFTAP_WAIT_TIMEOUT_NS = 7_500_000_000L
        private const val SOFTAP_POLL_MS = 250L
        private const val USER_CONNECT_WINDOW_NS = 30_000_000_000L
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13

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

        fun notifyUsbDeviceAttached() {
            activeController?.onUsbDeviceAttached()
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
