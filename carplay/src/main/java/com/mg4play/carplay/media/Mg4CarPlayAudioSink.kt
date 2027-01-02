package com.mg4play.carplay.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.evsuite.hardware.saic.SaicMediaPlayer
import com.mg4play.carplay.protocol.airplay.AudioCodecKind
import com.mg4play.carplay.protocol.airplay.AudioFormat
import com.mg4play.carplay.protocol.airplay.AudioStreamId
import com.mg4play.carplay.protocol.airplay.MicrophoneConfig
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Logical MG4 CarPlay DSP audio bus selected from AirPlay stream type & `audioType`. */
enum class Mg4CarPlayAudioBus {
    MEDIA,
    NAVIGATION,
    TELEPHONY,
    SIRI,
    ALERT,
}

/** Pure MG4 DSP routing table entry (unit-tested on JVM without Android runtime). */
data class Mg4CarPlayAudioRouteSpec(
    val bus: Mg4CarPlayAudioBus,
    val usage: Int,
    val contentType: Int,
    val saicSourceType: Int?,
    val focusGain: Int,
    val minBufferMs: Int,
)

/**
 * Pure routing policy matching stock MG4 `CarPlayAudioManager` + `libCarPlayPlatformAudio.so`:
 * - Media → `USAGE_MEDIA (1)` + `key_car_source_type = 50` (`bus0_media_out`)
 * - Alt/Navigation → `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (12)` + `key_car_source_type = 52`
 *   (`bus1_mix_out`, >= 210 ms normal mixer buffer, transient ducking)
 * - Telephony → `USAGE_VOICE_COMMUNICATION (2)` + `key_car_source_type = 53` (`bus3_phone_out`)
 * - Siri / Speech → `USAGE_ASSISTANT (16)`, untagged (`bus1_mix_out`, transient)
 * - Alert / Ring → `USAGE_NOTIFICATION_RINGTONE (6)`, untagged (`bus5_ring_out`, transient duck)
 */
object Mg4CarPlayAudioRouting {
    const val STREAM_TYPE_MAIN = 100
    const val STREAM_TYPE_ALT = 101
    const val STREAM_TYPE_MAIN_HIGH = 102

    const val NAV_MIN_BUFFER_MS = 210

    fun classify(streamType: Int, audioType: String): Mg4CarPlayAudioRouteSpec {
        val normalized = audioType.lowercase()
        return when {
            normalized == "telephony" -> Mg4CarPlayAudioRouteSpec(
                bus = Mg4CarPlayAudioBus.TELEPHONY,
                usage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
                contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
                saicSourceType = SaicCarAudioSource.SRC_CARPLAY_PHONE,
                focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                minBufferMs = 60,
            )
            normalized == "speechrecognition" -> Mg4CarPlayAudioRouteSpec(
                bus = Mg4CarPlayAudioBus.SIRI,
                usage = AudioAttributes.USAGE_ASSISTANT,
                contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
                saicSourceType = null,
                focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                minBufferMs = 60,
            )
            normalized == "alert" -> Mg4CarPlayAudioRouteSpec(
                bus = Mg4CarPlayAudioBus.ALERT,
                usage = AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
                saicSourceType = null,
                focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                minBufferMs = 80,
            )
            streamType == STREAM_TYPE_ALT || normalized == "navigation" || normalized == "alt" ->
                Mg4CarPlayAudioRouteSpec(
                    bus = Mg4CarPlayAudioBus.NAVIGATION,
                    usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
                    saicSourceType = SaicCarAudioSource.SRC_CARPLAY_NAVI,
                    focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                    minBufferMs = NAV_MIN_BUFFER_MS,
                )
            else -> Mg4CarPlayAudioRouteSpec(
                bus = Mg4CarPlayAudioBus.MEDIA,
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
                saicSourceType = SaicCarAudioSource.SRC_CARPLAY,
                focusGain = AudioManager.AUDIOFOCUS_GAIN,
                minBufferMs = MediaAudioBuffer.DEFAULT_MILLIS,
            )
        }
    }
}

/**
 * Native MG4 CarPlay DSP audio sink: decodes CarPlay RTP audio streams (AAC-LC, Opus, LPCM)
 * and routes each stream directly onto the corresponding SAIC DSP bus (`50`/`52`/`53`/Siri/Alert)
 * under `com.allgo.carplay.service`, without Bluetooth A2DP workarounds.
 */
class Mg4CarPlayAudioSink(
    context: Context,
    private val onMediaActiveChanged: (Boolean) -> Unit = {},
    private val onPhoneCallChanged: (Boolean) -> Unit = {},
    private val onSiriActiveChanged: (Boolean) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {

    private val appContext = context.applicationContext
    private val carPlayAudioManager: AudioManager? by lazy {
        SaicCarAudioSource.audioManagerFor(appContext, SaicCarAudioSource.PKG_ALLGO_CARPLAY)
    }

    private val stateLock = Any()
    private val focusLock = Any()
    private val duckLock = Any()
    private val renderers = ConcurrentHashMap<AudioStreamId, Mg4AudioRenderer>()
    private val activeMediaIds = LinkedHashSet<AudioStreamId>()
    private val activeCallIds = LinkedHashSet<AudioStreamId>()
    private val activeSiriIds = LinkedHashSet<AudioStreamId>()
    @Volatile private var closed = false
    private var publishedMediaActive = false
    private var focusDucked = false
    private var airPlayDucked = false

    internal val isMediaDucked: Boolean
        get() = synchronized(duckLock) { focusDucked || airPlayDucked }

    internal val currentMediaVolume: Float
        get() = if (isMediaDucked) DUCKED_VOLUME else FULL_VOLUME

    private val micUplinks = ConcurrentHashMap<AudioStreamId, MicrophoneUplink>()
    private val micRouteLock = Any()
    private var micSavedMode: Int? = null
    @Volatile private var micRouteActive = false

    fun onAudioStarted(id: AudioStreamId, format: AudioFormat) {
        if (closed) return
        val spec = Mg4CarPlayAudioRouting.classify(id.type, format.audioType)
        Log.i(
            TAG,
            "Audio started id=$id codec=${format.codec} rate=${format.sampleRate} ch=${format.channels} " +
                "bus=${spec.bus} saicSource=${spec.saicSourceType}",
        )
        val renderer = rendererFor(id, format, spec) ?: return
        renderer.start()
        // For MEDIA, defer SAIC DSP source claim until AudioTrack.play() actually enters
        // PLAYER_STATE_STARTED so MG4Dash/SystemUI observe live CarPlay audio immediately.
        if (spec.bus != Mg4CarPlayAudioBus.MEDIA) {
            updateBusMembership(id, spec.bus, active = true)
        }
    }

    fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        if (closed) return
        val spec = Mg4CarPlayAudioRouting.classify(id.type, format.audioType)
        rendererFor(id, format, spec)?.submit(rtp, sample)
    }

    fun onAudioStopped(id: AudioStreamId) {
        val removed = renderers.remove(id)
        removed?.close()
        updateBusMembership(id, removed?.spec?.bus, active = false)
    }

    fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        if (closed) return
        micUplinks.remove(id)?.close()
        activateMicrophoneRoute()
        val uplink = MicrophoneUplink(config)
        micUplinks[id] = uplink
        if (closed || !uplink.start()) {
            micUplinks.remove(id, uplink)
            uplink.close()
            if (micUplinks.isEmpty()) deactivateMicrophoneRoute()
        }
    }

    fun onMicrophoneStopped(id: AudioStreamId) {
        micUplinks.remove(id)?.close()
        if (micUplinks.isEmpty()) deactivateMicrophoneRoute()
    }

    /**
     * Handles SAIC / Android `AudioManager` focus transitions for the CarPlay MEDIA bus
     * (`AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` ducks active MEDIA tracks; `AUDIOFOCUS_GAIN` restores).
     */
    fun onAudioFocusChange(focusChange: Int) {
        if (closed) return
        val nextFocusDucked = when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> true
            AudioManager.AUDIOFOCUS_GAIN,
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> false
            else -> return
        }
        val volume = synchronized(duckLock) {
            if (focusDucked == nextFocusDucked) return
            focusDucked = nextFocusDucked
            if (focusDucked || airPlayDucked) DUCKED_VOLUME else FULL_VOLUME
        }
        applyMediaVolume(volume)
        onDiagnostic("Audio: focus change=$focusChange mediaVolume=$volume")
    }

    /** Handles iOS AirPlay `POST /command` `duckAudio` / `unduckAudio` for the CarPlay MEDIA bus. */
    fun setAirPlayDucked(ducked: Boolean, durationSecs: Double = 0.0) {
        if (closed) return
        val volume = synchronized(duckLock) {
            if (airPlayDucked == ducked) return
            airPlayDucked = ducked
            if (focusDucked || airPlayDucked) DUCKED_VOLUME else FULL_VOLUME
        }
        applyMediaVolume(volume)
        onDiagnostic("Audio: AirPlay duck=$ducked durationSecs=$durationSecs mediaVolume=$volume")
    }

    private fun applyMediaVolume(volume: Float) {
        renderers.values
            .filter { it.spec.bus == Mg4CarPlayAudioBus.MEDIA }
            .forEach { it.setVolume(volume) }
    }

    override fun close() {
        val allRenderers = synchronized(this) {
            closed = true
            renderers.values.toList().also { renderers.clear() }
        }
        allRenderers.forEach(Mg4AudioRenderer::close)

        synchronized(duckLock) {
            focusDucked = false
            airPlayDucked = false
        }

        val (hadCall, hadSiri) = synchronized(stateLock) {
            val c = activeCallIds.isNotEmpty()
            val s = activeSiriIds.isNotEmpty()
            activeMediaIds.clear()
            activeCallIds.clear()
            activeSiriIds.clear()
            c to s
        }
        syncMediaFocus()
        if (hadCall) onPhoneCallChanged(false)
        if (hadSiri) onSiriActiveChanged(false)

        val allMics = micUplinks.values.toList()
        micUplinks.clear()
        allMics.forEach(MicrophoneUplink::close)
        deactivateMicrophoneRoute()
    }

    @Synchronized
    private fun rendererFor(
        id: AudioStreamId,
        format: AudioFormat,
        spec: Mg4CarPlayAudioRouteSpec,
    ): Mg4AudioRenderer? {
        if (closed) return null
        val existing = renderers[id]
        if (existing != null && existing.format == format) return existing
        if (existing != null) {
            // Detach before closing so an in-flight startTrackPlayback() sees renderers[id] !== existing.
            renderers.remove(id, existing)
            existing.close()
        }
        val renderer = Mg4AudioRenderer(
            appContext = appContext,
            audioManager = carPlayAudioManager,
            format = format,
            spec = spec,
            initialVolume = if (spec.bus == Mg4CarPlayAudioBus.MEDIA) currentMediaVolume else FULL_VOLUME,
            onPlaybackStarted = { startedRenderer ->
                if (spec.bus == Mg4CarPlayAudioBus.MEDIA) {
                    updateBusMembership(id, spec.bus, active = true, expectedRenderer = startedRenderer)
                }
            },
            onDiagnostic = onDiagnostic,
        )
        renderers[id] = renderer
        return renderer
    }

    private fun updateBusMembership(
        id: AudioStreamId,
        bus: Mg4CarPlayAudioBus?,
        active: Boolean,
        expectedRenderer: Mg4AudioRenderer? = null,
    ) {
        var mediaChanged = false
        var callChangedTo: Boolean? = null
        var siriChangedTo: Boolean? = null

        synchronized(stateLock) {
            if (active && (closed || (expectedRenderer != null && renderers[id] !== expectedRenderer))) {
                return
            }
            if (active && bus != null) {
                when (bus) {
                    Mg4CarPlayAudioBus.MEDIA -> {
                        val before = activeMediaIds.isNotEmpty()
                        activeMediaIds.add(id)
                        if (!before) mediaChanged = true
                    }
                    Mg4CarPlayAudioBus.TELEPHONY -> {
                        val before = activeCallIds.isNotEmpty()
                        activeCallIds.add(id)
                        if (!before) callChangedTo = true
                    }
                    Mg4CarPlayAudioBus.SIRI -> {
                        val before = activeSiriIds.isNotEmpty()
                        activeSiriIds.add(id)
                        if (!before) siriChangedTo = true
                    }
                    else -> Unit
                }
            } else {
                if (activeMediaIds.remove(id) && activeMediaIds.isEmpty()) mediaChanged = true
                if (activeCallIds.remove(id) && activeCallIds.isEmpty()) callChangedTo = true
                if (activeSiriIds.remove(id) && activeSiriIds.isEmpty()) siriChangedTo = true
            }
        }

        if (mediaChanged) syncMediaFocus()
        callChangedTo?.let(onPhoneCallChanged)
        siriChangedTo?.let(onSiriActiveChanged)
    }

    /**
     * Serializes SAIC DSP source claim/release and [onMediaActiveChanged] across concurrent
     * renderer worker, control, and teardown threads so focus transitions never invert.
     */
    private fun syncMediaFocus() {
        synchronized(focusLock) {
            val wantActive = synchronized(stateLock) { !closed && activeMediaIds.isNotEmpty() }
            if (wantActive == publishedMediaActive) return
            publishedMediaActive = wantActive
            if (wantActive) {
                // Claim MG4 native CarPlay DSP source (50) only while entertainment audio plays.
                // Always also call claimCarPlay() after switchToCarPlay() so AudioFocus (source 50),
                // focus-loss/duck callbacks, and releaseCarPlay() work across all SWI variants.
                runCatching { SaicMediaPlayer.switchToCarPlay() }
                runCatching { SaicCarAudioSource.claimCarPlay(appContext) }
            } else {
                synchronized(duckLock) { focusDucked = false }
                runCatching { SaicCarAudioSource.releaseCarPlay(appContext) }
            }
            onMediaActiveChanged(wantActive)
        }
    }

    /**
     * Keeps MG4's audio mode in `MODE_IN_CALL` and unmuted while a phone/Siri mic stream runs so
     * the head unit captures the cabin mic instead of routing capture to a silent BT call bus.
     */
    private fun activateMicrophoneRoute() {
        val manager = carPlayAudioManager ?: return
        synchronized(micRouteLock) {
            if (micRouteActive) return
            val previous = manager.mode
            runCatching { manager.setMicrophoneMute(false) }
            val ok = runCatching { manager.mode = AudioManager.MODE_IN_CALL }
                .recoverCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
                .isSuccess
            if (ok) {
                micSavedMode = previous
                micRouteActive = true
                onDiagnostic("Audio: mic route active prevMode=$previous mode=${manager.mode}")
            }
        }
    }

    private fun deactivateMicrophoneRoute() {
        val manager = carPlayAudioManager ?: return
        synchronized(micRouteLock) {
            if (!micRouteActive) return
            val restore = micSavedMode ?: AudioManager.MODE_NORMAL
            runCatching { manager.mode = restore }
            micSavedMode = null
            micRouteActive = false
            onDiagnostic("Audio: mic route restored mode=$restore")
        }
    }

    companion object {
        private const val TAG = "MG4PlayAudio"
        internal const val FULL_VOLUME = 1.0f
        internal const val DUCKED_VOLUME = 0.25f
        internal const val MIN_OPUS_BYTES = 1

        /** RFC 6716 permits 1–3 byte Opus DTX / comfort-noise frames; only empty payloads are skipped. */
        internal fun isValidOpusPayload(payload: ByteArray): Boolean = payload.size >= MIN_OPUS_BYTES
    }
}

private class Mg4AudioRenderer(
    private val appContext: Context,
    private val audioManager: AudioManager?,
    val format: AudioFormat,
    val spec: Mg4CarPlayAudioRouteSpec,
    initialVolume: Float = Mg4CarPlayAudioSink.FULL_VOLUME,
    private val onPlaybackStarted: (Mg4AudioRenderer) -> Unit = {},
    private val onDiagnostic: (String) -> Unit,
) : Closeable {

    private data class Packet(val rtp: ByteArray, val sample: Int)

    private val queue = LinkedBlockingQueue<Packet>(MAX_QUEUED_PACKETS)
    // Android SoftOpus always outputs 48 kHz PCM regardless of negotiated RTP clock (16k/24k/48k).
    private val outputSampleRate =
        if (format.codec == AudioCodecKind.OPUS) OPUS_OUTPUT_SAMPLE_RATE else format.sampleRate
    private val frameBytes = if (format.channels >= 2) 4 else 2
    private val bufferInfo = MediaCodec.BufferInfo()
    private val trackLock = Any()

    @Volatile private var running = true
    @Volatile private var started = false
    @Volatile private var track: AudioTrack? = null
    @Volatile private var targetVolume: Float = initialVolume.coerceIn(0f, Mg4CarPlayAudioSink.FULL_VOLUME)
    private var codec: MediaCodec? = null
    private var focusRequest: AudioFocusRequest? = null
    private var pcmScratch = ByteArray(64 * 1024)
    private var playbackStarted = false
    private var prebufferBytes = 0
    private var startThresholdBytes = 0
    private var fadeApplied = false
    private var lastPcmWriteNs = 0L

    private val worker = Thread(::runLoop, "mg4play-audio-${spec.bus.name.lowercase()}").apply {
        isDaemon = true
    }

    @Synchronized
    fun start() {
        if (!running || started) return
        started = true
        worker.start()
    }

    fun submit(rtp: ByteArray, sample: Int) {
        if (!started) return
        if (!queue.offer(Packet(rtp, sample))) {
            // Drop oldest packet so wireless bursts stay bounded without stalling RTP thread.
            queue.poll()
            queue.offer(Packet(rtp, sample))
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, Mg4CarPlayAudioSink.FULL_VOLUME)
        targetVolume = clamped
        synchronized(trackLock) {
            track?.let { runCatching { it.setVolume(clamped) } }
        }
    }

    override fun close() {
        running = false
        synchronized(trackLock) {
            val activeTrack = track
            if (activeTrack != null) {
                // stop() unblocks WRITE_BLOCKING even if play() was never called during prebuffer.
                runCatching { activeTrack.stop() }
                runCatching { activeTrack.flush() }
            }
        }
        worker.interrupt()
        if (started && Thread.currentThread() !== worker) {
            runCatching { worker.join(CLOSE_JOIN_MS) }
        }
    }

    private fun runLoop() {
        try {
            if (!running) return
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            when (format.codec) {
                AudioCodecKind.AAC_LC -> configureDecoder(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> configureDecoder(MediaFormat.MIMETYPE_AUDIO_OPUS)
                AudioCodecKind.LPCM -> Unit
            }
            val attributes = SaicCarAudioSource.audioAttributes(
                usage = spec.usage,
                contentType = spec.contentType,
                sourceType = spec.saicSourceType,
            )
            createTrack(attributes)
            requestTransientFocusIfNeeded(attributes)

            while (running) {
                val packet = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                if (packet != null) handlePacket(packet)
                codec?.let(::drainDecoder)
                flushShortTailIfIdle()
            }
        } catch (_: InterruptedException) {
            // Stopped cleanly.
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            if (running) {
                Log.e(TAG, "Audio renderer error bus=${spec.bus}", error)
                onDiagnostic("Audio error bus=${spec.bus}: ${error.javaClass.simpleName}")
            }
        } finally {
            release()
        }
    }

    private fun configureDecoder(mime: String) {
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, outputSampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(littleEndianLong(OPUS_CODEC_DELAY_NS)))
                setByteBuffer("csd-2", ByteBuffer.wrap(littleEndianLong(OPUS_SEEK_PREROLL_NS)))
            }
        }
        codec = try {
            MediaCodec.createDecoderByType(mime).also {
                it.configure(mediaFormat, null, null, 0)
                it.start()
            }
        } catch (error: Exception) {
            Log.e(TAG, "Audio MediaCodec configure failed mime=$mime", error)
            null
        }
    }

    private fun createTrack(attributes: AudioAttributes) {
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val channelMask = if (format.channels >= 2) {
            AndroidAudioFormat.CHANNEL_OUT_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_OUT_MONO
        }
        val minBuffer = AudioTrack.getMinBufferSize(outputSampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.e(TAG, "Invalid AudioTrack minBuffer=$minBuffer rate=$outputSampleRate")
            return
        }

        val isMedia = spec.bus == Mg4CarPlayAudioBus.MEDIA
        val plan = MediaAudioBuffer.plan(
            isMedia = isMedia,
            sampleRate = outputSampleRate,
            channels = format.channels,
            minBufferBytes = minBuffer,
            mediaMillis = MediaAudioBuffer.DEFAULT_MILLIS,
        )
        val bytesPerSec = outputSampleRate.toLong() * frameBytes
        val busFloorBytes = ((bytesPerSec * spec.minBufferMs) / 1000L).toInt()
        val bufferBytes = maxOf(plan.trackBufferBytes, busFloorBytes)

        // Never request PERFORMANCE_MODE_LOW_LATENCY: MG4's bus1_mix_out requires normal mixer.
        val built = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setSampleRate(outputSampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .build()

        val actualCapacityBytes = runCatching { built.bufferCapacityInFrames * frameBytes }
            .getOrDefault(bufferBytes)
            .takeIf { it > 0 } ?: bufferBytes

        synchronized(trackLock) {
            if (!running) {
                runCatching { built.release() }
                return
            }
            val initialVol = targetVolume
            if (initialVol != Mg4CarPlayAudioSink.FULL_VOLUME) {
                runCatching { built.setVolume(initialVol) }
            }
            track = built
        }
        startThresholdBytes = if (isMedia) {
            MediaAudioBuffer.startBytesFor(plan.startBytes, actualCapacityBytes, PREBUFFER_CHUNK_BYTES)
        } else {
            minOf(minBuffer, actualCapacityBytes - PREBUFFER_CHUNK_BYTES)
                .coerceAtLeast(PREBUFFER_CHUNK_BYTES)
        }
        onDiagnostic(
            "Audio ready bus=${spec.bus} saicSrc=${spec.saicSourceType} codec=${format.codec} " +
                "rtpRate=${format.sampleRate} outRate=$outputSampleRate ch=${format.channels} " +
                "bufMs=${actualCapacityBytes * 1000L / bytesPerSec}",
        )
    }

    private fun requestTransientFocusIfNeeded(attributes: AudioAttributes) {
        // MEDIA focus is managed once at sink level via SaicMediaPlayer.switchToCarPlay / claimCarPlay.
        if (spec.bus == Mg4CarPlayAudioBus.MEDIA) return
        val am = audioManager ?: return
        val req = AudioFocusRequest.Builder(spec.focusGain)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        setVolume(Mg4CarPlayAudioSink.DUCKED_VOLUME)
                    AudioManager.AUDIOFOCUS_GAIN ->
                        setVolume(Mg4CarPlayAudioSink.FULL_VOLUME)
                }
            }
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun handlePacket(packet: Packet) {
        val rtp = packet.rtp
        if (rtp.size <= RTP_HEADER_LEN) return
        val timestampUs = (packet.sample.toLong() and 0xffff_ffffL) * 1_000_000L / format.sampleRate
        when (format.codec) {
            AudioCodecKind.LPCM -> {
                val pcm = rtp.copyOfRange(RTP_HEADER_LEN, rtp.size)
                byteSwapS16InPlace(pcm)
                writePcm(pcm, 0, pcm.size)
            }
            AudioCodecKind.AAC_LC -> {
                val rtpPayload = rtp.copyOfRange(RTP_HEADER_LEN, rtp.size)
                val accessUnit = MediaCodecSupport.extractAacAccessUnit(rtpPayload)
                if (accessUnit.isNotEmpty()) {
                    feedDecoder(
                        MediaCodecSupport.adtsFrame(accessUnit, format.sampleRate, format.channels),
                        timestampUs,
                    )
                }
            }
            AudioCodecKind.OPUS -> {
                val accessUnit = rtp.copyOfRange(RTP_HEADER_LEN, rtp.size)
                if (Mg4CarPlayAudioSink.isValidOpusPayload(accessUnit)) {
                    feedDecoder(accessUnit, timestampUs)
                }
            }
        }
    }

    private fun feedDecoder(payload: ByteArray, ptsUs: Long) {
        val activeCodec = codec ?: return
        val index = activeCodec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) return
        val input = activeCodec.getInputBuffer(index) ?: return
        input.clear()
        if (payload.size <= input.remaining()) {
            input.put(payload)
            activeCodec.queueInputBuffer(index, 0, payload.size, ptsUs, 0)
        } else {
            activeCodec.queueInputBuffer(index, 0, 0, 0L, 0)
        }
        drainDecoder(activeCodec)
    }

    private fun drainDecoder(activeCodec: MediaCodec) {
        while (running) {
            val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 0)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                outIndex >= 0 -> {
                    val size = bufferInfo.size
                    if (size > 0) {
                        val output = activeCodec.getOutputBuffer(outIndex)
                        if (output != null) {
                            if (size > pcmScratch.size) pcmScratch = ByteArray(size)
                            output.position(bufferInfo.offset)
                            output.limit(bufferInfo.offset + size)
                            output.get(pcmScratch, 0, size)
                            writePcm(pcmScratch, 0, size)
                        }
                    }
                    activeCodec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun writePcm(data: ByteArray, offset: Int, length: Int) {
        val activeTrack = track ?: return
        if (length <= 0) return
        if (!fadeApplied) {
            applyFadeIn(data, offset, length)
            fadeApplied = true
        }
        var written = 0
        while (written < length && running) {
            val chunk = if (playbackStarted) {
                length - written
            } else {
                minOf(length - written, PREBUFFER_CHUNK_BYTES)
            }
            val count = activeTrack.write(data, offset + written, chunk, AudioTrack.WRITE_BLOCKING)
            if (count <= 0) break
            written += count
            lastPcmWriteNs = System.nanoTime()
            if (!playbackStarted) {
                prebufferBytes += count
                if (prebufferBytes >= startThresholdBytes) {
                    startTrackPlayback(activeTrack)
                }
            }
        }
    }

    private fun flushShortTailIfIdle() {
        val activeTrack = track ?: return
        if (!playbackStarted && prebufferBytes > 0 && queue.isEmpty() &&
            System.nanoTime() - lastPcmWriteNs >= TAIL_FLUSH_WAIT_NS
        ) {
            startTrackPlayback(activeTrack)
        }
    }

    private fun startTrackPlayback(activeTrack: AudioTrack) {
        if (playbackStarted || !running) return
        activeTrack.play()
        playbackStarted = true
        onPlaybackStarted(this)
    }

    private fun applyFadeIn(data: ByteArray, offset: Int, length: Int) {
        val samples = (length - (length % 2)) / 2
        val fadeSamples = minOf(samples, maxOf(1, outputSampleRate / 100))
        for (i in 0 until fadeSamples) {
            val pos = offset + i * 2
            val sample = (data[pos].toInt() and 0xff) or (data[pos + 1].toInt() shl 8)
            val scaled = (sample.toLong() * (i + 1) / fadeSamples).toInt()
            data[pos] = scaled.toByte()
            data[pos + 1] = (scaled shr 8).toByte()
        }
    }

    private fun byteSwapS16InPlace(data: ByteArray) {
        for (i in 0 until data.size - 1 step 2) {
            val tmp = data[i]
            data[i] = data[i + 1]
            data[i + 1] = tmp
        }
    }

    private fun aacAudioSpecificConfig(): ByteArray {
        val freqIndex = MediaCodecSupport.aacFrequencyIndex(format.sampleRate)
        val value = (AAC_LC_OBJECT_TYPE shl 11) or (freqIndex shl 7) or (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = outputSampleRate.toByte()
        head[13] = (outputSampleRate ushr 8).toByte()
        head[14] = (outputSampleRate ushr 16).toByte()
        head[15] = (outputSampleRate ushr 24).toByte()
        return head
    }

    private fun littleEndianLong(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    @Synchronized
    private fun release() {
        focusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        focusRequest = null

        val activeCodec = codec
        codec = null
        if (activeCodec != null) {
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }

        val activeTrack = synchronized(trackLock) {
            track.also { track = null }
        }
        if (activeTrack != null) {
            runCatching { activeTrack.stop() }
            runCatching { activeTrack.flush() }
            runCatching { activeTrack.release() }
        }
    }

    companion object {
        private const val TAG = "MG4PlayAudio"
        private const val CLOSE_JOIN_MS = 500L
        private const val RTP_HEADER_LEN = 12
        private const val AAC_LC_OBJECT_TYPE = 2
        private const val OPUS_OUTPUT_SAMPLE_RATE = 48_000
        private const val OPUS_CODEC_DELAY_NS = 6_500_000L
        private const val OPUS_SEEK_PREROLL_NS = 80_000_000L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val POLL_MILLIS = 10L
        private const val TAIL_FLUSH_WAIT_NS = 500_000_000L
        private const val MAX_QUEUED_PACKETS = 192
        private const val PREBUFFER_CHUNK_BYTES = 2 * 1024
    }
}
