package com.mg4play.carplay.media

import android.content.Context
import android.util.Log
import android.view.Surface
import com.mg4play.carplay.hud.CarPlayClusterPolicy
import com.mg4play.carplay.protocol.airplay.AudioFormat
import com.mg4play.carplay.protocol.airplay.AudioStreamId
import com.mg4play.carplay.protocol.airplay.MediaSink
import com.mg4play.carplay.protocol.airplay.MicrophoneConfig
import com.mg4play.carplay.protocol.airplay.VideoCodec
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MG4-native [MediaSink] bridging decrypted CarPlay screen, audio, microphone, and iAP tunnel
 * callbacks to [Mg4CarPlayVideoDecoder] (MediaTek low-latency H.264) and [Mg4CarPlayAudioSink]
 * (native SAIC DSP buses 50/52/53/Siri/Alert).
 */
class Mg4CarPlayMediaSink(
    context: Context,
    private val defaultWidth: Int = 1280,
    private val defaultHeight: Int = 720,
    private val altDefaultWidth: Int = CarPlayClusterPolicy.CLUSTER_MAP_WIDTH,
    private val altDefaultHeight: Int = CarPlayClusterPolicy.CLUSTER_MAP_HEIGHT,
    private val onFirstFrameRendered: (Int) -> Unit = {},
    private val onClusterStreamChanged: (Boolean) -> Unit = {},
    private val onMediaPlaybackChanged: (Boolean) -> Unit = {},
    private val onPhoneCallChanged: (Boolean) -> Unit = {},
    private val onSiriActiveChanged: (Boolean) -> Unit = {},
    private val onIapMessageReceived: (ByteArray) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
) : MediaSink, Closeable {

    private val audioSink = Mg4CarPlayAudioSink(
        context = context,
        onMediaActiveChanged = onMediaPlaybackChanged,
        onPhoneCallChanged = onPhoneCallChanged,
        onSiriActiveChanged = onSiriActiveChanged,
        onDiagnostic = onDiagnostic,
    )

    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val activeScreenStreams = ConcurrentHashMap.newKeySet<Int>()
    private val videoDecoders = ConcurrentHashMap<Int, Mg4CarPlayVideoDecoder>()
    private val pendingCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val recoveryHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val diagnosticHandlers = ConcurrentHashMap<Int, (String) -> Unit>()
    private val recoveryInFlight = ConcurrentHashMap<Int, AtomicBoolean>()
    @Volatile private var closed = false
    private val recoveryExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mg4play-video-recovery").apply { isDaemon = true }
    }

    fun setSurface(surface: Surface?, streamType: Int = STREAM_TYPE_MAIN_SCREEN) {
        if (surface != null) {
            surfaces[streamType] = surface
        } else {
            surfaces.remove(streamType)
        }
        videoDecoders[streamType]?.setSurface(surface)
    }

    fun requestKeyFrame(streamType: Int = STREAM_TYPE_MAIN_SCREEN) {
        val inFlight = recoveryInFlight.computeIfAbsent(streamType) { AtomicBoolean(false) }
        if (!inFlight.compareAndSet(false, true)) return
        runCatching {
            recoveryExecutor.execute {
                try {
                    recoveryHandlers[streamType]?.invoke()
                } catch (error: Exception) {
                    Log.w(TAG, "Keyframe recovery callback failed (stream=$streamType): ${error.message}")
                } finally {
                    inFlight.set(false)
                }
            }
        }.onFailure { inFlight.set(false) }
    }

    /** Forwards SAIC / Android audio focus changes (e.g. CAN_DUCK / GAIN) to the CarPlay audio sink. */
    fun onAudioFocusChange(focusChange: Int) {
        audioSink.onAudioFocusChange(focusChange)
    }

    internal val isMediaDucked: Boolean
        get() = audioSink.isMediaDucked

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        recoveryHandlers[type] = handler
    }

    override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        diagnosticHandlers[type] = handler
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        pendingCodec[type] = codec
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        if (closed || type !in activeScreenStreams) return
        val codec = pendingCodec[type] ?: VideoCodec.H264
        decoderFor(type).configure(codec, codecData)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        if (closed || type !in activeScreenStreams) return
        decoderFor(type).submit(naluBytes)
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        if (!active) {
            activeScreenStreams.remove(type)
            // Detach surface before closing decoder so any late frame cannot spawn a decoder on a
            // cluster surface about to be released by CarPlayClusterBlit.
            if (type == STREAM_TYPE_ALT_SCREEN) {
                surfaces.remove(type)
            }
            recoveryHandlers.remove(type)
            diagnosticHandlers.remove(type)
            recoveryInFlight.remove(type)
            pendingCodec.remove(type)
            videoDecoders.remove(type)?.close()
            if (type == STREAM_TYPE_ALT_SCREEN) {
                onClusterStreamChanged(false)
            }
        } else if (!closed) {
            activeScreenStreams.add(type)
            if (type == STREAM_TYPE_ALT_SCREEN) {
                onClusterStreamChanged(true)
            }
        }
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        audioSink.onAudioStarted(id, format)
    }

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        audioSink.onAudioRtp(id, format, rtp, sample)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        audioSink.onAudioStopped(id)
    }

    override fun onAudioDuckChanged(ducked: Boolean, durationSecs: Double) {
        audioSink.setAirPlayDucked(ducked, durationSecs)
    }

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        audioSink.onMicrophoneStarted(id, config)
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        audioSink.onMicrophoneStopped(id)
    }

    override fun onIapMessage(bytes: ByteArray) {
        onIapMessageReceived(bytes)
    }

    override fun close() {
        closed = true
        activeScreenStreams.clear()
        val decoders = videoDecoders.values.toList()
        videoDecoders.clear()
        decoders.forEach(Mg4CarPlayVideoDecoder::close)
        recoveryHandlers.clear()
        diagnosticHandlers.clear()
        recoveryInFlight.clear()
        pendingCodec.clear()
        surfaces.clear()
        recoveryExecutor.shutdownNow()
        audioSink.close()
    }

    private fun decoderFor(type: Int): Mg4CarPlayVideoDecoder =
        videoDecoders.computeIfAbsent(type) {
            val (decoderWidth, decoderHeight) = if (type == STREAM_TYPE_ALT_SCREEN) {
                altDefaultWidth to altDefaultHeight
            } else {
                defaultWidth to defaultHeight
            }
            Mg4CarPlayVideoDecoder(
                streamType = type,
                initialSurface = surfaces[type],
                defaultWidth = decoderWidth,
                defaultHeight = decoderHeight,
                requestKeyFrame = { requestKeyFrame(type) },
                onFirstFrameRendered = { onFirstFrameRendered(type) },
                onDiagnostic = { msg ->
                    diagnosticHandlers[type]?.invoke(msg)
                    onDiagnostic(msg)
                },
            )
        }

    companion object {
        private const val TAG = "MG4PlayMediaSink"
        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
    }
}
