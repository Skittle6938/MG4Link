/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.airplay

import android.util.Log
import com.mg4play.carplay.protocol.transport.BlockingDuplexByteStream
import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/** Identity of one CarPlay audio stream: the stream type plus its CarPlay audio type. */
data class AudioStreamId(val type: Int, val audioType: String)

/** Rendering seam for the decrypted CarPlay media streams. */
interface MediaSink {
    fun onVideoCodec(type: Int, codec: VideoCodec) {}
    fun onVideoConfig(type: Int, codecData: ByteArray) {}
    fun onVideoFrame(type: Int, naluBytes: ByteArray) {}
    fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {}
    fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {}
    fun onScreenStreamActive(type: Int, active: Boolean) {}
    fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {}
    fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {}
    fun onAudioStopped(id: AudioStreamId) {}
    fun onAudioDuckChanged(ducked: Boolean, durationSecs: Double = 0.0) {}
    fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {}
    fun onMicrophoneStopped(id: AudioStreamId) {}
    fun onIapMessage(bytes: ByteArray) {}
}

/**
 * Concrete [AirPlayMediaHandler] that binds the screen, audio and iAP2 DataStream ports,
 * decrypts their payloads, and hands decoded media to a [MediaSink]. Telephony and speech
 * streams can additionally return a PCM microphone uplink through the sink.
 */
class CarPlayMediaEngine(
    private val sink: MediaSink,
    private val microphoneEnabled: Boolean = false,
    private val audioCaptureDirectory: File? = null,
) : AirPlayMediaHandler {
    internal data class StreamKey(
        val session: AirPlaySession,
        val type: Int,
        val audioType: String = "",
    )

    private data class AudioMeta(
        val type: Int,
        val format: AudioFormat,
        val connectionId: Any?,
        val playoutLatencyMs: Int,
        @Volatile var firstSample: Int? = null,
        @Volatile var originNs: Long? = null,
    )

    private data class PendingIapTunnel(
        val bridge: AirPlayIapTunnelStream,
        val handler: (BlockingDuplexByteStream) -> Boolean,
    )

    private val streams = ConcurrentHashMap<StreamKey, Closeable>()
    private val streamConnectionIds = ConcurrentHashMap<StreamKey, String>()
    private val audioMeta = ConcurrentHashMap<StreamKey, AudioMeta>()
    private val activeMicrophones = ConcurrentHashMap<StreamKey, MicrophoneConfig>()
    private val audioCaptures = ConcurrentHashMap<StreamKey, AudioPacketCapture>()
    private val pendingIapTunnels = ConcurrentHashMap<AirPlaySession, PendingIapTunnel>()
    private val videoSettingsChannels = ConcurrentHashMap<AirPlaySession, VideoSettingsChannel>()
    @Volatile private var nextRemoteControlStreamId = FIRST_REMOTE_CONTROL_STREAM_ID
    @Volatile private var iapTunnelHandler: ((BlockingDuplexByteStream) -> Boolean)? = null

    override fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {
        iapTunnelHandler = handler
    }

    override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
        val key = outputKey(session, stream) ?: return null
        val streamKey = StreamKey(session, type)
        val connectionIdDecimal = unsignedPlistDecimal(stream["streamConnectionID"])
        Log.i(TAG, "airplay screen key connectionID=$connectionIdDecimal")
        val screen = ScreenStream(key, session::logDebug, bindAddress = session.localAddress)
        sink.setVideoDiagnosticHandler(type) {
            if (it == "first frame rendered") session.videoFrameRendered()
            session.logDebug("Video: $it")
        }
        sink.setVideoRecoveryHandler(type) {
            if (streams[streamKey] === screen) {
                // The cluster asks for a keyframe of its own screen; the plain command is the main screen's.
                val command = if (type == STREAM_TYPE_ALT_SCREEN) {
                    mapOf("type" to "forceKeyFrame", "params" to mapOf("uuid" to AirPlayInfoPlist.ALT_UUID))
                } else {
                    mapOf("type" to "forceKeyFrame")
                }
                val sent = session.sendCommand(command)
                session.logDebug("Video recovery: requested keyframe sent=$sent")
            }
        }
        val port = screen.listen(
            object : ScreenStream.Listener {
                override fun onCodec(codec: VideoCodec) = sink.onVideoCodec(type, codec)
                override fun onConfig(codecData: ByteArray) = sink.onVideoConfig(type, codecData)
                override fun onFrame(naluBytes: ByteArray) = sink.onVideoFrame(type, naluBytes)
                override fun onClosed(cause: Throwable?) {
                    Log.w(
                        TAG,
                        "screen stream ended type=$type reason=${cause?.message ?: "peer EOF"}",
                    )
                    val wasActive = streams.remove(streamKey, screen)
                    if (wasActive) {
                        streamConnectionIds.remove(streamKey)
                    }
                    screen.close()
                    if (wasActive) {
                        sink.onScreenStreamActive(type, false)
                    }
                    // Never kill the entire CarPlay session for optional alt-screen (111), and
                    // let RTSP TEARDOWN / control EOF handle clean main-screen EOF (cause == null).
                    if (type == STREAM_TYPE_MAIN_SCREEN && cause != null && wasActive) {
                        session.close()
                    }
                }
            },
        )
        streams.put(streamKey, screen)?.close()
        if (connectionIdDecimal != null) {
            streamConnectionIds[streamKey] = connectionIdDecimal
        } else {
            streamConnectionIds.remove(streamKey)
        }
        sink.onScreenStreamActive(type, true)
        return port
    }

    override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        val audioType = stream["audioType"]?.toString()?.lowercase() ?: "default"
        // Concurrent streams may share a type (e.g. music, guidance and Siri can all arrive as
        // type 100); only the same (type, audioType) pair replaces a previous stream.
        val streamKey = StreamKey(session, type, audioType)
        val streamId = AudioStreamId(type, audioType)
        Log.i(
            TAG,
            "airplay audio onAudio type=$type audioType=$audioType closingPrevious=${streams.containsKey(streamKey)} " +
                "activeStreams=${streams.size}",
        )
        streams.remove(streamKey)?.close()
        streamConnectionIds.remove(streamKey)
        audioMeta.remove(streamKey)
        audioCaptures.remove(streamKey)?.close()
        if (activeMicrophones.remove(streamKey) != null) sink.onMicrophoneStopped(streamId)
        sink.onAudioStopped(streamId)

        val key = outputKey(session, stream) ?: return null
        val format = AudioStreamCodec.fromFormatBits(
            (stream["audioFormat"] as? Number)?.toLong() ?: 0L,
            type,
            audioType,
        )
        Log.i(
            TAG,
            "airplay audio format type=$type audioType=$audioType codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "micPort=${(stream["dataPort"] as? Number)?.toInt() ?: 0}",
        )
        val connectionId = stream["streamConnectionID"]
        val connectionIdDecimal = unsignedPlistDecimal(connectionId)
        val latencyMs = (stream["audioLatencyMs"] as? Number)?.toInt() ?: 0
        val meta = AudioMeta(type, format, connectionId, latencyMs)
        val microphone = microphoneConfig(session, type, stream, format)
        Log.i(
            TAG,
            "airplay audio microphone=${microphone != null} type=$type audioType=${format.audioType} " +
                "dataPort=${(stream["dataPort"] as? Number)?.toInt() ?: 0} " +
                "connectionId=${stream["streamConnectionID"] ?: 0} sharedSecret=${session.sharedSecret != null}",
        )

        val capture = audioCaptureDirectory?.let { AudioPacketCapture(it, type) }
        if (capture != null) audioCaptures[streamKey] = capture
        val audio = AudioStream(key, type, session::logDebug, bindAddress = session.localAddress)
        val (dataPort, controlPort) = audio.listen(
            object : AudioStream.Listener {
                override fun onStarted(firstSample: Int) {
                    meta.firstSample = firstSample
                    meta.originNs = System.nanoTime()
                    sink.onAudioStarted(streamId, format, firstSample)
                }

                override fun onRtp(rtp: ByteArray, sample: Int) =
                    sink.onAudioRtp(streamId, format, rtp, sample)

                override fun onPacket(
                    wire: ByteArray,
                    rtp: ByteArray?,
                    sample: Int?,
                    error: Throwable?,
                ) {
                    capture?.record(wire, rtp, sample, error)
                }
            },
        )
        streams[streamKey] = audio
        if (connectionIdDecimal != null) {
            streamConnectionIds[streamKey] = connectionIdDecimal
        }
        audioMeta[streamKey] = meta
        // Start microphone uplink immediately on SETUP (do not wait for first downlink RTP packet,
        // which clips or blocks silent Siri/dictation/telephony sessions).
        if (microphone != null) {
            activeMicrophones[streamKey] = microphone
            sink.onMicrophoneStarted(streamId, microphone)
        }
        return linkedMapOf(
            "type" to type,
            "dataPort" to dataPort,
            "controlPort" to controlPort,
            "streamConnectionID" to unsignedPlistInteger(connectionId ?: 0L),
        )
    }

    override fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase() ?: return null
        if (session.videoInCar) videoDataStream(session, uuid, stream)?.let { return it }
        if (uuid != IAP_DATASTREAM_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        session.logDebug(
            "AirPlay iAP SETUP uuid=$uuid seed=$seed " +
                "streamConnectionID=${unsignedPlistDecimal(stream["streamConnectionID"]) ?: "none"}",
        )
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            DATASTREAM_OUTPUT_KEY.toByteArray(Charsets.US_ASCII),
            32,
        )
        val tunnel = IapTunnel(
            readKey = key,
            bindAddress = session.localAddress
                ?: when (session.remoteAddress) {
                    is Inet6Address -> InetAddress.getByName("::")
                    is Inet4Address -> InetAddress.getByName("0.0.0.0")
                    else -> InetAddress.getByName("0.0.0.0")
                },
        )
        val bridge = AirPlayIapTunnelStream(session, tunnel)
        val handler = iapTunnelHandler
        val port = try {
            if (handler != null) {
                val boundPort = bridge.listen()
                session.logDebug(
                    "AirPlay iAP tunnel listening address=" +
                        "${session.localAddress?.hostAddress ?: "wildcard"} port=$boundPort",
                )
                replacePendingIapTunnel(session, PendingIapTunnel(bridge, handler))
                boundPort
            } else {
                tunnel.listen(
                    object : IapTunnel.Listener {
                        override fun onIap(bytes: ByteArray) = sink.onIapMessage(bytes)

                        override fun onClosed(cause: Throwable?) {
                            Log.w(
                                TAG,
                                "iAP tunnel ended reason=${cause?.message ?: "peer EOF"}",
                            )
                            session.close()
                        }
                    },
                )
            }
        } catch (error: Throwable) {
            bridge.close()
            throw error
        }
        val dataKey = StreamKey(session, STREAM_TYPE_DATA)
        streams[dataKey] = if (handler != null) bridge else tunnel
        unsignedPlistDecimal(stream["streamConnectionID"])?.let { streamConnectionIds[dataKey] = it }
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    /**
     * Video in car: the settings channel gets its own encrypted socket; the remote control sessions that
     * carry playback have none (controlType 1), their messages arrive as commands with X-Apple-StreamID.
     */
    private fun videoDataStream(session: AirPlaySession, uuid: String, stream: Map<String, Any?>): Map<String, Any?>? {
        if (uuid in VideoInCar.REMOTE_CONTROL_UUIDS && (stream["controlType"] as? Number)?.toInt() == 1) {
            return linkedMapOf("type" to STREAM_TYPE_DATA, "streamID" to nextRemoteControlStreamId++)
        }
        if (uuid != VideoInCar.SETTINGS_CHANNEL_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        fun key(label: String) = AirPlayCrypto.hkdfSha512(
            shared, "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII), label.toByteArray(Charsets.US_ASCII), 32,
        )
        val channel = VideoSettingsChannel(key(DATASTREAM_OUTPUT_KEY), key(DATASTREAM_INPUT_KEY)) { session.logDebug(it) }
        val port = channel.listen(session.localAddress ?: InetAddress.getByName("::"))
        videoSettingsChannels.put(session, channel)?.close()
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to VIDEO_SETTINGS_STREAM_ID, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    override fun onSetupResponseSent(session: AirPlaySession) {
        val pending = pendingIapTunnels.remove(session) ?: return
        val attached = try {
            pending.handler(pending.bridge)
        } catch (error: Throwable) {
            Log.w(TAG, "iAP tunnel relay attachment failed", error)
            false
        }
        if (!attached) {
            Log.w(TAG, "iAP tunnel relay attachment was rejected after SETUP")
            pending.bridge.close()
            session.close()
        }
    }

    override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
        val active = audioMeta.entries
            .filter { it.key.session === session }
            .map { it.value }
        if (active.isEmpty()) return null
        val streams = active.map { meta ->
            val entry = linkedMapOf<String, Any?>(
                "type" to meta.type,
                "sampleRate" to meta.format.sampleRate,
            )
            val firstSample = meta.firstSample
            val originNs = meta.originNs
            if (firstSample != null && originNs != null) {
                val nowNs = System.nanoTime()
                val elapsedSec = Math.max(
                    0.0,
                    (nowNs - originNs) / 1e9 - meta.playoutLatencyMs / 1000.0,
                )
                val firstUnsigned = firstSample.toLong() and 0xffff_ffffL
                val sampleTime = (firstUnsigned + Math.round(elapsedSec * meta.format.sampleRate)) and
                    0xffff_ffffL
                entry["streamConnectionID"] = unsignedPlistInteger(meta.connectionId ?: 0L)
                entry["timestamp"] = session.syncedNtp()
                entry["timestampRawNs"] = nowNs
                entry["sampleTime"] = sampleTime
            }
            entry
        }
        return linkedMapOf("streams" to streams)
    }

    override fun hasActiveStream(session: AirPlaySession, type: Int): Boolean =
        streams.keys.any { it.session === session && it.type == type }

    override fun onDuckAudio(session: AirPlaySession, durationSecs: Double) {
        sink.onAudioDuckChanged(ducked = true, durationSecs = durationSecs)
    }

    override fun onUnduckAudio(session: AirPlaySession, durationSecs: Double) {
        sink.onAudioDuckChanged(ducked = false, durationSecs = durationSecs)
    }

    override fun onTeardown(session: AirPlaySession, type: Int) {
        onTeardown(session, TeardownStream(type))
    }

    override fun onTeardown(session: AirPlaySession, stream: TeardownStream) {
        val type = stream.type
        if (type == STREAM_TYPE_DATA && (stream.streamId == null || stream.streamId == 1L)) {
            clearPendingIapTunnel(session)
        }
        val candidates = streams.keys.filter { it.session === session && it.type == type }
        val tornDown = if (stream.streamConnectionId != null || stream.audioType != null) {
            val byConnectionId = stream.streamConnectionId?.let { targetConnId ->
                candidates.filter { streamConnectionIds[it] == targetConnId }
            }.orEmpty()
            if (byConnectionId.isNotEmpty()) {
                byConnectionId
            } else if (stream.audioType != null) {
                candidates.filter { it.audioType == stream.audioType }
            } else {
                emptyList()
            }
        } else {
            candidates
        }
        Log.i(
            TAG,
            "airplay onTeardown type=$type audioType=${stream.audioType} " +
                "connId=${stream.streamConnectionId} closing=${tornDown.size}/${candidates.size}",
        )
        tornDown.forEach { key ->
            val streamId = AudioStreamId(key.type, key.audioType)
            if (activeMicrophones.remove(key) != null) sink.onMicrophoneStopped(streamId)
            audioMeta.remove(key)
            streamConnectionIds.remove(key)
            audioCaptures.remove(key)?.close()
            if (isAudioStreamType(key.type)) sink.onAudioStopped(streamId)
            streams.remove(key)?.close()
        }
        if (isScreenStreamType(type) && (tornDown.isNotEmpty() || !hasActiveStream(session, type))) {
            sink.onScreenStreamActive(type, false)
        }
    }

    override fun onSessionClosed(session: AirPlaySession) {
        clearPendingIapTunnel(session)
        videoSettingsChannels.remove(session)?.close()
        val sessionStreams = streams.keys.filter { it.session === session }
        // Close sockets BEFORE notifying sink teardown so late packets cannot recreate a decoder
        // while cluster EGL surfaces are being released.
        sessionStreams.forEach { key ->
            streams.remove(key)?.close()
            streamConnectionIds.remove(key)
        }
        sessionStreams
            .filter { isScreenStreamType(it.type) }
            .forEach { sink.onScreenStreamActive(it.type, false) }

        val micKeys = activeMicrophones.keys.filter { it.session === session }
        micKeys.forEach { key ->
            if (activeMicrophones.remove(key) != null) {
                sink.onMicrophoneStopped(AudioStreamId(key.type, key.audioType))
            }
        }
        val audioKeys = (
            audioMeta.keys.filter { it.session === session } +
                sessionStreams.filter { isAudioStreamType(it.type) }
            ).distinct()
        audioKeys.forEach { key ->
            audioMeta.remove(key)
            streamConnectionIds.remove(key)
            audioCaptures.remove(key)?.close()
            sink.onAudioStopped(AudioStreamId(key.type, key.audioType))
        }
        audioCaptures.keys.filter { it.session === session }.forEach { key ->
            audioCaptures.remove(key)?.close()
        }
        sink.onAudioDuckChanged(ducked = false, durationSecs = 0.0)
    }

    private fun replacePendingIapTunnel(session: AirPlaySession, next: PendingIapTunnel) {
        val previous = pendingIapTunnels.put(session, next)
        previous?.bridge?.close()
    }

    private fun clearPendingIapTunnel(session: AirPlaySession? = null) {
        if (session == null) {
            val pending = pendingIapTunnels.values.toList()
            pendingIapTunnels.clear()
            pending.forEach { it.bridge.close() }
            return
        }
        pendingIapTunnels.remove(session)?.bridge?.close()
    }

    private fun outputKey(session: AirPlaySession, stream: Map<String, Any?>): ByteArray? {
        return dataStreamKey(session, stream, DATASTREAM_OUTPUT_KEY)
    }

    private fun microphoneConfig(
        session: AirPlaySession,
        type: Int,
        stream: Map<String, Any?>,
        format: AudioFormat,
    ): MicrophoneConfig? {
        if (!microphoneEnabled) {
            Log.i(TAG, "microphone config skipped reason=disabled type=$type")
            return null
        }
        if (type != STREAM_TYPE_MAIN_AUDIO) {
            Log.i(TAG, "microphone config skipped reason=streamType type=$type")
            return null
        }
        if (format.audioType != "telephony" && format.audioType != "speechrecognition") {
            Log.i(TAG, "microphone config skipped reason=audioType audioType=${format.audioType}")
            return null
        }
        val port = (stream["dataPort"] as? Number)?.toInt()
        if (port == null || port !in 1..65535) {
            Log.i(TAG, "microphone config skipped reason=port port=$port")
            return null
        }
        val host = session.remoteAddress
        if (host == null) {
            Log.i(TAG, "microphone config skipped reason=noRemoteHost")
            return null
        }
        val key = dataStreamKey(session, stream, DATASTREAM_INPUT_KEY)
        if (key == null) {
            Log.i(
                TAG,
                "microphone config skipped reason=noInputKey sharedSecret=${session.sharedSecret != null} " +
                    "connectionId=${stream["streamConnectionID"] ?: 0}",
            )
            return null
        }
        val formatBits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val framesPerPacket = (stream["framesPerPacket"] as? Number)?.toInt() ?: 0
        val frameMillis = if (format.codec == AudioCodecKind.OPUS) {
            20
        } else if (framesPerPacket > 0) {
            Math.round(framesPerPacket * 1000.0 / format.sampleRate).toInt().coerceIn(5, 60)
        } else {
            20
        }
        val opusBitrate = when {
            formatBits and OPUS_48K != 0L -> 96_000
            formatBits and OPUS_24K != 0L -> 64_000
            else -> 48_000
        }
        // Phone calls and WhatsApp voice notes negotiate Opus 16 kHz (0x10000000); Siri/Gemini
        // negotiate 48 kHz. Treating 16 kHz as 48 kHz stamps every 20 ms packet as 60 ms and the
        // phone plays the voice chopped.
        val micSampleRate = if (format.codec == AudioCodecKind.OPUS) {
            when {
                formatBits and OPUS_48K != 0L -> 48_000
                formatBits and OPUS_24K != 0L -> 24_000
                formatBits and OPUS_16K != 0L -> 16_000
                else -> format.sampleRate
            }
        } else {
            format.sampleRate
        }
        Log.i(TAG, "microphone opus/pcm rate=$micSampleRate formatBits=0x${formatBits.toString(16)} codec=${format.codec}")
        return MicrophoneConfig(
            audioType = format.audioType,
            sampleRate = micSampleRate,
            channels = format.channels,
            payloadType = type,
            frameMillis = frameMillis,
            host = host,
            port = port,
            key = key,
            codec = format.codec,
            bitrate = if (format.codec == AudioCodecKind.OPUS) opusBitrate else null,
            localAddress = session.localAddress,
        )
    }

    private fun dataStreamKey(
        session: AirPlaySession,
        stream: Map<String, Any?>,
        label: String,
    ): ByteArray? {
        val shared = session.sharedSecret ?: return null
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"]) ?: return null
        return AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
    }

    private fun isScreenStreamType(type: Int): Boolean =
        type == STREAM_TYPE_MAIN_SCREEN || type == STREAM_TYPE_ALT_SCREEN

    private fun isAudioStreamType(type: Int): Boolean =
        type == STREAM_TYPE_MAIN_AUDIO ||
            type == STREAM_TYPE_ALT_AUDIO ||
            type == STREAM_TYPE_MAIN_HIGH_AUDIO

    private companion object {
        const val TAG = "MG4PlayMedia"
        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130
        const val DATASTREAM_OUTPUT_KEY = "DataStream-Output-Encryption-Key"
        const val DATASTREAM_INPUT_KEY = "DataStream-Input-Encryption-Key"
        const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"
        const val VIDEO_SETTINGS_STREAM_ID = 2L
        const val FIRST_REMOTE_CONTROL_STREAM_ID = 3L
        const val OPUS_16K = 0x10000000L
        const val OPUS_24K = 0x20000000L
        const val OPUS_48K = 0x40000000L
    }
}

internal fun unsignedPlistDecimal(value: Any?): String? = when (value) {
    is Long -> java.lang.Long.toUnsignedString(value)
    is Int -> Integer.toUnsignedString(value)
    is Short -> (value.toInt() and 0xffff).toString()
    is Byte -> (value.toInt() and 0xff).toString()
    is BigInteger -> if (value.signum() >= 0) value.toString() else null
    else -> (value as? Number)?.toLong()?.let(java.lang.Long::toUnsignedString)
}

internal fun unsignedPlistInteger(value: Any?): Any = when (value) {
    is Long -> if (value < 0) BigInteger(java.lang.Long.toUnsignedString(value)) else value
    is Int -> if (value < 0) BigInteger(Integer.toUnsignedString(value)) else value
    else -> value ?: 0L
}
