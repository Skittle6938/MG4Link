/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.airplay

import android.util.Log
import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.transport.BlockingDuplexByteStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class AirPlayDeviceInfo(
    val name: String,
    val deviceId: String,
    val wifiMac: String,
    val model: String,
)

/** Session lifecycle and command callbacks for the driver/UI layer. */
interface AirPlaySessionListener {
    fun onSessionActive(session: AirPlaySession) {}
    fun onSessionEnded(session: AirPlaySession) {}
    fun onVideoFrameRendered(session: AirPlaySession) {}
    fun onTransportError(message: String) {}
    fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {}
    fun onHostUiRequested(session: AirPlaySession) {}
    fun onDisableBluetoothRequested(session: AirPlaySession, deviceId: String) {}
    fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {}
    /** Video in car: a playback message on a remote control session (X-Apple-StreamID). */
    fun onRemoteControlMessage(session: AirPlaySession, streamId: Long, message: Map<String, Any?>) {}
    /** Video in car: requestUI "videoplayback:", the iPhone asks the car to show its video player. */
    fun onVideoPlaybackUiRequested(session: AirPlaySession) {}
    fun onDebugLog(message: String) {}
}

/** One stream entry inside an RTSP TEARDOWN request. */
data class TeardownStream(
    val type: Int,
    val streamId: Long? = null,
    val streamConnectionId: String? = null,
    val audioType: String? = null,
)

/** Stream transport seam; media decode/render is supplied by a later layer. */
interface AirPlayMediaHandler {
    fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? = null
    fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onFeedback(session: AirPlaySession): Map<String, Any?>? = null
    fun onTeardown(session: AirPlaySession, type: Int) {}
    fun onTeardown(session: AirPlaySession, stream: TeardownStream) {
        onTeardown(session, stream.type)
    }
    fun hasActiveStream(session: AirPlaySession, type: Int): Boolean = false
    fun onDuckAudio(session: AirPlaySession, durationSecs: Double = 0.0) {}
    fun onUnduckAudio(session: AirPlaySession, durationSecs: Double = 0.0) {}
    fun onSessionClosed(session: AirPlaySession) {}
    fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {}
    fun onSetupResponseSent(session: AirPlaySession) {}
}

/**
 * One CarPlay AirPlay control connection.
 *
 * It owns the RTSP framing, pairing/auth/info routing, the encrypted event channel used for HID
 * input, stream SETUP/TEARDOWN routing, the NTP timing exchange, and the keep-alive socket.
 */
class AirPlaySession(
    private val socket: Socket,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val mfi: MfiAuthenticator?,
    private val listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,
    private val onDisableBluetooth: (deviceId: String) -> Unit = {},
) : Closeable {
    internal val pairSetup = PairSetup(identity, pairings)
    internal val pairVerify = PairVerify(identity, pairings)
    internal var cipher: ControlCipher? = null
    internal var encBuf = ByteArray(0)
    internal var deviceBtMac = ""
    internal val activeStreams = linkedSetOf<Int>()

    /** Counts the iPhone's cluster stream setups; 0 while no cluster stream is up. */
    @Volatile var clusterStream = 0
        private set
    private var clusterStreamSetups = 0

    private val closed = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)
    private var eventServer: ServerSocket? = null
    private var eventSocket: Socket? = null
    private var eventCipher: ControlCipher? = null
    private var eventCseq = 0
    private var pendingNightMode: Boolean? = null
    private val firstTouchSendLogged = AtomicBoolean(false)
    private val touchSendFailureLogged = AtomicBoolean(false)
    private val ntp = NtpClock()
    private var keepAliveSocket: DatagramSocket? = null
    private var keepAliveThread: Thread? = null
    private val eventWriteLock = Any()
    private val eventThreads = CopyOnWriteArrayList<Thread>()
    private val touchStateLock = Any()
    private var lastDownContactIds: Set<Int> = emptySet()
    private var activeMoveSlot: java.util.concurrent.atomic.AtomicReference<List<AirPlayContact>?>? = null
    private val asyncEventExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "airplay-event-tx").apply { isDaemon = true }
    }

    internal val eventLocalAddress: InetAddress? get() = eventServer?.inetAddress
    internal val keepAliveLocalAddress: InetAddress? get() = keepAliveSocket?.localAddress
    internal val ntpLocalAddress: InetAddress? get() = ntp.localAddress

    val host: String = socket.inetAddress?.hostAddress ?: ""
    val localAddress: InetAddress? = socket.localAddress
    private val peerAddress: InetAddress? = socket.inetAddress
    internal val remoteAddress: InetAddress?
        get() = (socket.remoteSocketAddress as? InetSocketAddress)?.address
    val controllerId: String? get() = pairVerify.verifiedControllerId
    val sharedSecret: ByteArray? get() = pairVerify.shared?.copyOf()
    val videoInCar: Boolean get() = config.videoInCar
    @Volatile private var videoPlaybackEnabled = false

    fun syncedNtp(): BigInteger = ntp.syncedNtp()

    internal fun logDebug(message: String) = debugLog(message)

    internal fun videoFrameRendered() {
        if (!closed.get()) listener.onVideoFrameRendered(this)
    }

    internal fun logTrace(message: String) = trace(message)

    fun start() {
        Thread(::runControl, "airplay-control").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        safeClose(socket)
        try {
            media.onSessionClosed(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay media stream teardown failed", error)
        }
        teardown()
        if (notified.compareAndSet(false, true)) listener.onSessionEnded(this)
    }

    /**
     * Asks the iPhone to draw CarPlay's cluster UI on the alt screen (showUI with the display's URL,
     * then a keyframe) or to stop drawing it (stopUI). The stream stays up either way; CarKit handles
     * both as car-initiated commands for a screen UUID.
     */
    fun setClusterUiShown(shown: Boolean): Boolean {
        val uuid = AirPlayInfoPlist.ALT_UUID
        if (!shown) return sendCommand(mapOf("type" to "stopUI", "params" to mapOf("uuid" to uuid)))
        val url = config.cluster?.initialUrl ?: return false
        return sendCommand(mapOf("type" to "showUI", "params" to mapOf("uuid" to uuid, "url" to url))) &&
            sendCommand(mapOf("type" to "forceKeyFrame", "params" to mapOf("uuid" to uuid)))
    }

    fun sendCommand(command: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        sendCommandLocked(command)
    }

    /** Enqueues an AirPlay event command off the caller/main thread to avoid NetworkOnMainThreadException. */
    fun sendCommandAsync(command: Map<String, Any?>): Boolean {
        if (closed.get()) return false
        return try {
            asyncEventExecutor.execute {
                if (!closed.get()) sendCommand(command)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * A message on a video in car remote control session, framed like the iPhone's own: POST /command
     * with X-Apple-StreamID and {params: {data: bplist(message)}}.
     */
    fun sendRemoteControlMessage(streamId: Long, message: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        sendCommandLocked(
            linkedMapOf("params" to linkedMapOf("data" to BplistCodec.encode(message))),
            "X-Apple-StreamID: $streamId\r\n",
        )
    }

    /**
     * Video in car: tells the iPhone whether video may play now; otherwise it plays audio only. Sent only
     * when SETUP enabled video, so an iPhone without it never gets the command.
     */
    fun setVideoPlaybackAllowed(allowed: Boolean): Boolean = videoPlaybackEnabled && sendCommand(
        linkedMapOf("type" to "setVideoPlaybackAllowed", "params" to linkedMapOf("videoPlaybackAllowed" to allowed)),
    )

    private fun sendCommandLocked(command: Map<String, Any?>, extraHeaders: String = ""): Boolean {
        val socket = eventSocket ?: return false
        val cipher = eventCipher ?: return false
        eventCseq++
        val body = BplistCodec.encode(command)
        val head = "POST /command RTSP/1.0\r\n" + extraHeaders +
            "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "CSeq: $eventCseq\r\n\r\n"
        trace("airplay event tx headers=$head bodyHex=${body.toHex()}")
        return try {
            val bytes = cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body)
            val output = socket.getOutputStream()
            output.write(bytes)
            output.flush()
            true
        } catch (error: Exception) {
            Log.w(TAG, "airplay event command failed type=${command["type"]}", error)
            close()
            false
        }
    }

    fun sendTouch(contacts: List<AirPlayContact>): Boolean {
        if (closed.get()) return false
        val scaled = contacts.map {
            it.copy(x = it.x * config.main.widthPixels, y = it.y * config.main.heightPixels)
        }
        val currentDownIds = scaled.filter { it.down }.mapTo(HashSet()) { it.id }
        val isPureMove: Boolean
        synchronized(touchStateLock) {
            isPureMove = scaled.isNotEmpty() &&
                scaled.all { it.down } &&
                currentDownIds == lastDownContactIds
            if (isPureMove) {
                val existingSlot = activeMoveSlot
                if (existingSlot != null) {
                    existingSlot.set(scaled)
                    return true
                }
                val newSlot = java.util.concurrent.atomic.AtomicReference<List<AirPlayContact>?>(scaled)
                activeMoveSlot = newSlot
                return try {
                    asyncEventExecutor.execute {
                        val latest = synchronized(touchStateLock) {
                            if (activeMoveSlot === newSlot) activeMoveSlot = null
                            newSlot.getAndSet(null)
                        } ?: return@execute
                        if (!closed.get()) writeTouchReport(latest)
                    }
                    true
                } catch (_: Exception) {
                    if (activeMoveSlot === newSlot) activeMoveSlot = null
                    false
                }
            }
            // State transition (ACTION_DOWN / ACTION_POINTER_DOWN / ACTION_UP / ACTION_POINTER_UP /
            // ACTION_CANCEL): seal any active move slot without discarding its queued payload, then
            // enqueue this transition in strict FIFO order so rapid taps never drop ACTION_DOWN.
            lastDownContactIds = currentDownIds
            activeMoveSlot = null
            return enqueueTouchWrite(scaled)
        }
    }

    private fun enqueueTouchWrite(scaled: List<AirPlayContact>): Boolean {
        return try {
            asyncEventExecutor.execute {
                if (!closed.get()) writeTouchReport(scaled)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun writeTouchReport(scaled: List<AirPlayContact>): Boolean {
        val report = AirPlayHid.touchReport(scaled)
        val sent = sendHidReport(AirPlayHid.TOUCH_HID_UID, report)
        if (sent && firstTouchSendLogged.compareAndSet(false, true)) {
            val first = scaled.firstOrNull()
            Log.i(
                TAG,
                "airplay touch report sent contacts=${scaled.size} first=" +
                    "(${first?.x},${first?.y},down=${first?.down}) report=${report.toHexString()}",
            )
        } else if (!sent && touchSendFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "airplay touch dropped: event channel is not ready")
        }
        return sent
    }

    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true) {
        sendCommandAsync(hidReportCommand(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(state)))
        if (momentary) {
            sendCommandAsync(hidReportCommand(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState())))
        }
    }

    fun sendKnobSelect(down: Boolean) =
        sendCommandAsync(hidReportCommand(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState(select = down))))

    fun sendMedia(index: Int) {
        sendCommandAsync(hidReportCommand(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(index)))
        sendCommandAsync(hidReportCommand(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(0)))
    }

    fun sendTelephony(index: Int) {
        sendCommandAsync(hidReportCommand(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(index)))
        sendCommandAsync(hidReportCommand(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(0)))
    }

    fun invokeSiri() {
        sendCommandAsync(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 2)))
        sendCommandAsync(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 3)))
    }

    fun sendIapMessage(data: ByteArray, timeoutMillis: Long = 0L): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val command = linkedMapOf<String, Any?>(
            "type" to "iAPSendMessage",
            "params" to linkedMapOf("data" to data),
        )
        if (timeoutMillis == 0L) return sendCommand(command)

        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        while (true) {
            val sent = synchronized(eventWriteLock) {
                if (eventSocket == null || eventCipher == null) {
                    null
                } else {
                    sendCommandLocked(command)
                }
            }
            if (sent != null) return sent
            if (closed.get()) return false

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) return false
            val sleepMillis = minOf(
                EVENT_READY_POLL_MILLIS,
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
            ).coerceAtLeast(1)
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun setNightMode(night: Boolean): Boolean {
        if (closed.get()) return false
        return try {
            asyncEventExecutor.execute {
                if (closed.get()) return@execute
                synchronized(eventWriteLock) {
                    pendingNightMode = night
                    sendPendingNightModeLocked()
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sendPendingNightModeLocked(): Boolean {
        val night = pendingNightMode ?: return true
        val sent = sendCommandLocked(
            linkedMapOf("type" to "setNightMode", "params" to linkedMapOf("nightMode" to night)),
        )
        if (sent) pendingNightMode = null
        return sent
    }

    private fun hidReportCommand(uid: Int, report: ByteArray): Map<String, Any?> = linkedMapOf(
        "type" to "hidSendReport",
        "uuid" to uid.toString(16),
        "hidReport" to report,
    )

    private fun sendHidReport(uid: Int, report: ByteArray): Boolean =
        sendCommand(hidReportCommand(uid, report))

    private fun runControl() {
        com.mg4play.carplay.protocol.network.TcpLiveness.configure(socket) { debugLog(it) }
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        var accumulated = ByteArray(0)
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var closeReason = "session closed"
        try {
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) {
                    closeReason = "peer EOF"
                    break
                }
                var plaintext = buffer.copyOf(count)
                val activeCipher = cipher
                if (activeCipher != null) {
                    if (encBuf.size + plaintext.size > MAX_CONTROL_BUFFER_BYTES) {
                        closeReason = "control encrypted buffer limit exceeded"
                        Log.w(TAG, "airplay $closeReason")
                        break
                    }
                    encBuf += plaintext
                    val decrypted = try {
                        activeCipher.decrypt(encBuf)
                    } catch (error: Exception) {
                        closeReason = "control decrypt failed: ${error.message ?: error.javaClass.simpleName}"
                        Log.e(TAG, "airplay $closeReason encrypted=${encBuf.size}", error)
                        break
                    }
                    encBuf = decrypted.rest
                    plaintext = decrypted.data
                }
                if (accumulated.size + plaintext.size > MAX_CONTROL_BUFFER_BYTES) {
                    closeReason = "control plaintext buffer limit exceeded"
                    Log.w(TAG, "airplay $closeReason")
                    break
                }
                accumulated += plaintext
                val parsed = RtspMessage.parseMessages(accumulated)
                accumulated = parsed.rest
                for (request in parsed.messages) {
                    val cseq = request.headers["cseq"] ?: "-"
                    val path = request.path.lowercase()
                    val showInDebugOverlay =
                        !path.endsWith("/feedback") &&
                            !(request.method == "POST" && path.endsWith("/command"))
                    debugLog(
                        "airplay rx ${request.method} ${request.path} cseq=$cseq body=${request.body.size}",
                        showInDebugOverlay,
                    )
                    trace(
                        "airplay control rx headers=${request.headers} " +
                            "bodyHex=${request.body.toHex()}",
                    )
                    val response = try {
                        handle(request)
                    } catch (error: Exception) {
                        Log.e(
                            TAG,
                            "airplay handler failed ${request.method} ${request.path} cseq=$cseq",
                            error,
                        )
                        RtspMessage.Response(status = 500)
                    }
                    debugLog(
                        "airplay tx status=${response.status ?: 200} cseq=$cseq body=${response.body.size}",
                        showInDebugOverlay,
                    )
                    val wire = RtspMessage.buildResponse(request, response)
                    trace("airplay control tx wireHex=${wire.toHex()}")
                    output.write(cipher?.encrypt(wire) ?: wire)
                    if (cipher == null && pairVerify.controlKeys != null) {
                        val keys = pairVerify.controlKeys!!
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        debugLog("airplay control encryption enabled")
                    }
                }
                output.flush()
                notifySetupResponseSent()
            }
        } catch (error: Exception) {
            closeReason = "control I/O failed: ${error.message ?: error.javaClass.simpleName}"
            if (!closed.get()) Log.e(TAG, "airplay $closeReason", error)
        } finally {
            debugLog("airplay control closing reason=$closeReason activeStreams=$activeStreams")
            close()
        }
    }

    private fun handle(request: RtspMessage.Request): RtspMessage.Response {
        val authenticated = pairVerify.isVerified && cipher != null
        when (request.method) {
            "SETUP" -> {
                if (!authenticated) return RtspMessage.Response(status = 403)
                return handleSetup(request)
            }
            "RECORD" -> {
                if (!authenticated) return RtspMessage.Response(status = 403)
                listener.onSessionActive(this)
                return RtspMessage.Response(status = 200)
            }
            "TEARDOWN" -> {
                if (!authenticated) return RtspMessage.Response(status = 403)
                return handleTeardown(request)
            }
        }

        val path = request.path.lowercase()
        return when {
            path.endsWith("/pair-setup") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairSetup.handle(request.body),
            )
            path.endsWith("/pair-verify") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairVerify.handle(request.body),
            )
            path.endsWith("/auth-setup") -> {
                val authenticator = mfi
                if (authenticator == null) {
                    Log.w(TAG, "airplay /auth-setup rejected: MFi authenticator unavailable")
                    return RtspMessage.Response(status = 400)
                }
                val body = try {
                    MfiSapAuthSetup.handle(request.body, authenticator)
                } catch (error: java.io.IOException) {
                    Log.e(
                        TAG,
                        "airplay /auth-setup MFi I/O failed: ${error.message ?: error.javaClass.simpleName}",
                        error,
                    )
                    debugLog(
                        "airplay /auth-setup MFi I/O failed: ${error.message ?: error.javaClass.simpleName}",
                    )
                    return RtspMessage.Response(status = 500)
                }
                if (body == null) RtspMessage.Response(status = 400)
                else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
            }
            path.endsWith("/info") -> {
                val info = AirPlayInfoPlist.build(config)
                if (request.body.isNotEmpty()) {
                    val requestInfo = try {
                        BplistCodec.decode(request.body).toString()
                    } catch (_: Exception) {
                        "<unparseable ${request.body.size} bytes>"
                    }
                    debugLog("airplay /info request=$requestInfo")
                }
                Log.i(
                    TAG,
                    "airplay /info features=${info["features"]} " +
                        "audioFormats=${(info["audioFormats"] as? List<*>)?.size ?: 0} " +
                        "audioLatencies=${(info["audioLatencies"] as? List<*>)?.size ?: 0}",
                )
                debugLog("airplay /info displays=${info["displays"]}")
                RtspMessage.Response(
                    headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                    body = BplistCodec.encode(info),
                )
            }
            request.method == "POST" && path.endsWith("/command") -> {
                if (!authenticated) RtspMessage.Response(status = 403)
                else handleCommand(request)
            }
            request.method == "POST" && path.endsWith("/feedback") -> {
                if (!authenticated) return RtspMessage.Response(status = 403)
                val body = media.onFeedback(this)
                if (body == null) {
                    RtspMessage.Response(status = 200)
                } else {
                    RtspMessage.Response(
                        headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                        body = BplistCodec.encode(body),
                    )
                }
            }
            else -> RtspMessage.Response(status = 200)
        }
    }

    private fun notifySetupResponseSent() {
        try {
            media.onSetupResponseSent(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay SETUP response callback failed", error)
        }
    }

    private fun debugLog(message: String, uiVisible: Boolean = true) {
        // Feedback keepalives and HID commands are intentionally hidden from the UI. They can run
        // many times per second while interacting with CarPlay, so do not mirror them to logcat.
        if (uiVisible) Log.i(TAG, message)
        if (!uiVisible) return
        try {
            listener.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(TAG, "debug log callback failed", error)
        }
    }

    private fun trace(message: String) {
        try {
            listener.onDebugLog("TRACE $message")
        } catch (error: Exception) {
            Log.w(TAG, "trace log callback failed", error)
        }
    }

    private fun handleSetup(request: RtspMessage.Request): RtspMessage.Response {
        val dict = try {
            asMap(BplistCodec.decode(request.body)) ?: return RtspMessage.Response(status = 400)
        } catch (error: Exception) {
            Log.e(TAG, "airplay SETUP plist decode failed body=${request.body.size}", error)
            return RtspMessage.Response(status = 400)
        }
        debugLog("airplay SETUP keys=${dict.keys.sorted()}")
        val streams = dict["streams"] as? List<*>
        if (streams != null) {
            val responseStreams = handleStreams(streams)
            debugLog("airplay SETUP response streams=$responseStreams")
            val body = BplistCodec.encode(linkedMapOf("streams" to responseStreams))
            trace("airplay SETUP response bplistHex=${body.toHex()}")
            return RtspMessage.Response(headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE), body = body)
        }

        val name = string(dict["name"])
        val deviceId = string(dict["deviceID"])
        val wifiMac = string(dict["macAddress"]).lowercase()
        val model = string(dict["model"])
        debugLog(AirPlayPeerDiagnostics.summary(model, string(dict["osVersion"]), string(dict["sourceVersion"])))
        if (deviceId.isNotEmpty()) deviceBtMac = deviceId
        if (name.isNotEmpty() || deviceId.isNotEmpty() || wifiMac.isNotEmpty()) {
            listener.onDeviceInfo(this, AirPlayDeviceInfo(name, deviceId, wifiMac, model))
        }

        val peerTimingPort = long(dict["timingPort"])?.toInt() ?: 0
        val response = linkedMapOf<String, Any?>(
            "timingPort" to openTiming(peerTimingPort),
            "eventPort" to openEvent(),
        )
        if (dict["keepAliveLowPower"] == true || dict["keepAliveLowPower"] == 1L) {
            response["keepAlivePort"] = openKeepAlive()
        }
        val features = setupEnabledFeatures(config, dict["features"] as? List<*>)
        videoPlaybackEnabled = VideoInCar.FEATURE in features
        response["enabledFeatures"] = features
        return RtspMessage.Response(
            headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
            body = BplistCodec.encode(response),
        )
    }

    private fun handleStreams(streams: List<*>): List<Any?> {
        val result = arrayListOf<Any?>()
        for (entry in streams) {
            val stream = asMap(entry) ?: continue
            val type = long(stream["type"])?.toInt() ?: continue
            debugLog("airplay SETUP stream type=$type payload=$stream")
            when (type) {
                STREAM_TYPE_MAIN_SCREEN, STREAM_TYPE_ALT_SCREEN -> {
                    val port = media.onScreen(this, type, stream)
                    debugLog("airplay screen stream type=$type dataPort=${port ?: "rejected"}")
                    if (port != null) {
                        activeStreams.add(type)
                        if (type == STREAM_TYPE_ALT_SCREEN) clusterStream = ++clusterStreamSetups
                        result.add(linkedMapOf("type" to type, "dataPort" to port))
                    }
                }
                STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO -> {
                    val streamResponse = media.onAudio(this, type, stream)
                    debugLog(
                        "airplay audio stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"} " +
                            "controlPort=${streamResponse?.get("controlPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                STREAM_TYPE_DATA -> {
                    val streamResponse = media.onDataStream(this, stream)
                    debugLog(
                        "airplay data stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        result.add(streamResponse)
                    }
                }
                else -> debugLog("airplay unsupported stream type=$type")
            }
        }
        return result
    }

    private fun handleCommand(request: RtspMessage.Request): RtspMessage.Response {
        val body = try {
            asMap(BplistCodec.decode(request.body)) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap<String, Any?>()
        }
        val type = string(body["type"])
        val params = asMap(body["params"]) ?: emptyMap()
        debugLog("airplay command type=$type keys=${params.keys.sorted()}")
        val streamId = request.headers["x-apple-streamid"]?.toLongOrNull()
        val data = params["data"] as? ByteArray
        if (streamId != null && data != null) {
            runCatching { asMap(BplistCodec.decode(data)) }.getOrNull()
                ?.let { listener.onRemoteControlMessage(this, streamId, it) }
            return RtspMessage.Response(status = 200)
        }
        when (type) {
            "requestUI" -> {
                if (string(params["url"]) == VideoInCar.UI_URL) {
                    listener.onVideoPlaybackUiRequested(this)
                } else {
                    listener.onHostUiRequested(this)
                }
            }
            "disableBluetooth" -> {
                val btDeviceId = string(params["deviceID"]).ifEmpty { deviceBtMac }
                runCatching {
                    onDisableBluetooth(btDeviceId)
                    listener.onDisableBluetoothRequested(this, btDeviceId)
                }.onFailure { err ->
                    Log.w(TAG, "airplay disableBluetooth callback failed: ${err.message}")
                }
            }
            "duckAudio" -> {
                val durationSecs = (params["durationSecs"] as? Number)?.toDouble() ?: 0.0
                runCatching { media.onDuckAudio(this, durationSecs) }
                    .onFailure { err -> Log.w(TAG, "airplay duckAudio handler failed: ${err.message}") }
            }
            "unduckAudio" -> {
                val durationSecs = (params["durationSecs"] as? Number)?.toDouble() ?: 0.0
                runCatching { media.onUnduckAudio(this, durationSecs) }
                    .onFailure { err -> Log.w(TAG, "airplay unduckAudio handler failed: ${err.message}") }
            }
        }
        listener.onCommand(this, type, params)
        return RtspMessage.Response(status = 200)
    }

    private fun handleTeardown(request: RtspMessage.Request): RtspMessage.Response {
        val decodedBody = try {
            BplistCodec.decode(request.body)
        } catch (_: Exception) {
            null
        }
        val streamsToTearDown = teardownStreams(decodedBody)

        debugLog(
            "airplay TEARDOWN streams=${streamsToTearDown ?: "all"} activeBefore=$activeStreams " +
                "body=${request.body.size} bytes payload=$decodedBody",
        )
        trace("airplay TEARDOWN raw${request.body.size}Hex=${request.body.toHex()}")

        if (streamsToTearDown == null) {
            val allTypes = activeStreams.toList()
            activeStreams.clear()
            allTypes.forEach { media.onTeardown(this, it) }
        } else {
            // Do not gate on Set<Int>.remove(type): concurrent type=100 audio streams (media,
            // alert, speechRecognition) share the same type and tear down independently.
            streamsToTearDown.forEach { entry ->
                media.onTeardown(this, entry)
                if (!media.hasActiveStream(this, entry.type)) {
                    activeStreams.remove(entry.type)
                }
            }
        }
        if (STREAM_TYPE_ALT_SCREEN !in activeStreams) clusterStream = 0
        return RtspMessage.Response(status = 200)
    }

    private fun bindAddress(): InetAddress = localAddress ?: InetAddress.getByName("::")

    private fun openTiming(peerPort: Int): Int {
        val port = ntp.listen(bindAddress())
        if (peerPort > 0) peerAddress?.let { ntp.start(it, peerPort) }
        return port
    }

    private fun openKeepAlive(): Int {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindAddress(), 0))
        keepAliveSocket = socket
        keepAliveThread = Thread({ runKeepAlive(socket) }, "airplay-keepalive").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    private fun runKeepAlive(socket: DatagramSocket) {
        val buffer = ByteArray(512)
        while (!closed.get()) {
            try {
                socket.receive(DatagramPacket(buffer, buffer.size))
            } catch (_: Exception) {
                if (closed.get()) return
            }
        }
    }

    private fun openEvent(): Int {
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress(), 0), 50)
        }
        eventServer = server
        spawnEvent("airplay-event-accept") { acceptEvent(server) }
        return server.localPort
    }

    private fun teardown() {
        asyncEventExecutor.shutdownNow()
        ntp.close()
        safeClose(keepAliveSocket)
        keepAliveSocket = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        safeClose(eventServer)
        eventServer = null
        val sockToClose: Socket?
        synchronized(eventWriteLock) {
            sockToClose = eventSocket
            eventSocket = null
            eventCipher = null
        }
        safeClose(sockToClose)
        eventThreads.forEach { it.interrupt() }
        eventThreads.clear()
    }

    private fun acceptEvent(server: ServerSocket) {
        try {
            val socket = server.accept()
            socket.setSoLinger(true, 0)
            debugLog("airplay event connection accepted from ${socket.remoteSocketAddress}")
            val shared = pairVerify.shared
            if (shared == null) {
                Log.e(TAG, "airplay event rejected: pair-verify shared secret unavailable")
                safeClose(socket)
                close()
                return
            }
            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Read-Encryption-Key".asciiBytes(),
                32,
            )
            val nextCipher = ControlCipher(readKey, writeKey)
            synchronized(eventWriteLock) {
                eventSocket = socket
                eventCipher = nextCipher
                sendPendingNightModeLocked()
            }
            runEventRead(socket, nextCipher)
        } catch (error: Exception) {
            if (!closed.get()) {
                Log.e(TAG, "airplay event accept failed", error)
                close()
            }
        }
    }

    private fun runEventRead(socket: Socket, cipher: ControlCipher) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            var encrypted = ByteArray(0)
            var plaintext = ByteArray(0)
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                if (encrypted.size + count > MAX_CONTROL_BUFFER_BYTES) {
                    Log.w(TAG, "airplay event encrypted buffer limit exceeded")
                    break
                }
                encrypted += buffer.copyOf(count)
                val decrypted = try {
                    cipher.decrypt(encrypted)
                } catch (error: Exception) {
                    Log.e(TAG, "airplay event decrypt failed encrypted=${encrypted.size}", error)
                    break
                }
                encrypted = decrypted.rest
                if (plaintext.size + decrypted.data.size > MAX_CONTROL_BUFFER_BYTES) {
                    Log.w(TAG, "airplay event plaintext buffer limit exceeded")
                    break
                }
                plaintext += decrypted.data
                val parsed = RtspMessage.parseMessages(plaintext)
                plaintext = parsed.rest
                for (message in parsed.messages) {
                    if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) continue
                    debugLog(
                        "airplay event rx ${message.method} ${message.path} cseq=${message.headers["cseq"] ?: "-"} body=${message.body.size}",
                    )
                    val response = RtspMessage.buildResponse(message, RtspMessage.Response(status = 200))
                    trace(
                        "airplay event rx headers=${message.headers} " +
                            "bodyHex=${message.body.toHex()}",
                    )
                    trace("airplay event tx wireHex=${response.toHex()}")
                    synchronized(eventWriteLock) {
                        output.write(cipher.encrypt(response))
                        output.flush()
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) Log.e(TAG, "airplay event read failed", error)
        } finally {
            debugLog("airplay event connection closed")
            synchronized(eventWriteLock) {
                if (eventSocket === socket) {
                    eventSocket = null
                    eventCipher = null
                }
            }
            safeClose(socket)
            if (!closed.get()) close()
        }
    }

    private fun spawnEvent(name: String, body: () -> Unit) {
        val thread = Thread(body, name).apply { isDaemon = true }
        eventThreads.add(thread)
        thread.start()
    }

    private companion object {
        const val TAG = "MG4PlayAirPlay"
        const val PLIST_CONTENT_TYPE = "application/x-apple-binary-plist"
        const val PAIRING_CONTENT_TYPE = "application/pairing+tlv8"
        const val OCTET_CONTENT_TYPE = "application/octet-stream"

        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130

        const val READ_CHUNK_BYTES = 16 * 1024
        const val MAX_CONTROL_BUFFER_BYTES = 2 * 1024 * 1024
        const val EVENT_READY_POLL_MILLIS = 25L
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** The features SETUP enables; video in car only when configured and the iPhone [proposed] it. */
internal fun setupEnabledFeatures(config: AirPlayConfig, proposed: List<*>?): List<String> {
    val features = mutableListOf<String>()
    if (config.hevc) features.add("hevc")
    features.add("iAPChannel")
    features.add("viewAreas")
    if (config.cluster != null) features.add("altScreen")
    if (config.videoInCar && proposed.orEmpty().contains(VideoInCar.FEATURE)) features.add(VideoInCar.FEATURE)
    return features
}

/**
 * The stream types a TEARDOWN body closes, or null when it names none (the whole session). Several
 * type-130 streams can be open, the iAP tunnel (streamID 1) and video in car's data streams; tearing
 * down one of the latter must not close the iAP tunnel.
 */
internal fun teardownStreams(body: Any?): List<TeardownStream>? {
    val entries = ((body as? Map<*, *>)?.get("streams") as? List<*>).orEmpty().mapNotNull { entry ->
        val stream = entry as? Map<*, *> ?: return@mapNotNull null
        val type = (stream["type"] as? Number)?.toInt() ?: return@mapNotNull null
        val streamId = (stream["streamID"] as? Number)?.toLong()
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"])
        val audioType = (stream["audioType"] as? String)?.lowercase()?.takeIf { it.isNotEmpty() }
        TeardownStream(
            type = type,
            streamId = streamId,
            streamConnectionId = connectionId,
            audioType = audioType,
        )
    }
    if (entries.isEmpty()) return null
    return entries.filterNot { it.type == 130 && it.streamId != null && it.streamId != 1L }
}

internal fun teardownStreamTypes(body: Any?): List<Int>? =
    teardownStreams(body)?.map { it.type }

internal fun safeClose(closeable: Closeable?) {
    try {
        closeable?.close()
    } catch (_: Exception) {
        // Best-effort close.
    }
}

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun asMap(value: Any?): Map<String, Any?>? {
    val map = value as? Map<*, *> ?: return null
    val result = LinkedHashMap<String, Any?>(map.size)
    for ((key, entry) in map) result[key.toString()] = entry
    return result
}

private fun string(value: Any?): String = value as? String ?: ""

private fun long(value: Any?): Long? = (value as? Number)?.toLong()
