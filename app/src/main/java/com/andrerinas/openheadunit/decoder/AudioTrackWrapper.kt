package com.andrerinas.openheadunit.decoder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.evsuite.hardware.saic.SaicCarAudioSource
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.audiofx.Equalizer
import android.os.Build
import android.os.Process
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AudioTrackWrapper(
    stream: Int,
    sampleRateInHz: Int,
    bitDepth: Int,
    channelCount: Int,
    private val isAac: Boolean = false,
    gain: Float,
    private val audioLatencyMultiplier: Int = 8,
    private val audioQueueCapacity: Int = 0,
    private val channelId: Int = -1,
    private val attachHwDspEqualizer: Boolean = false,
    /** >0 enables Wi‑Fi media jitter: larger track + delay play() until this many ms are queued. */
    private val mediaBufferMillis: Int = 0,
    /**
     * Called once for every chunk handed to [write], when it leaves this wrapper: played, decoded,
     * flushed or refused. The phone's media ack is sent from here, so its unacked window really
     * bounds how far ahead of the speakers it can be, instead of every burst being acked on arrival
     * and then dropped here when the queue overflowed (heard as sped-up, choppy music).
     */
    private val onChunkDone: (() -> Unit)? = null,
    internal val assistantPlayback: Boolean = false,
) : Thread() {

    private data class AudioChunk(
        val data: ByteArray,
        val size: Int
    )

    companion object {
        /** Where the voice limiter starts rounding peaks off (about -6 dBFS). */
        private const val LIMIT_KNEE = 16_384
        private const val RECEIVING_WINDOW_MS = 300L
        private const val PLAYING_WINDOW_MS = 3_000L
        private const val AUDIO_BUFFER_POOL_LIMIT = 16
        private const val MIN_POOLED_AUDIO_BUFFER_SIZE = 4096
        private const val AAC_INPUT_TIMEOUT_US = 20_000L
        private const val AAC_OUTPUT_FIRST_TIMEOUT_US = 10_000L
        private const val AAC_INPUT_MAX_ATTEMPTS = 10
        private const val AAC_MAX_FORMAT_CHANGES = 4
    }

    private val audioTrack: AudioTrack?
    private var decoder: MediaCodec? = null
    private val codecBufferInfo = MediaCodec.BufferInfo()
    private var equalizer: Equalizer? = null
    @Volatile private var musicTrackStopped = false

    // Limit queue capacity to provide backpressure to the network thread if audio playback is slow
    private val dataQueue = if (audioQueueCapacity > 0)
        LinkedBlockingQueue<AudioChunk>(audioQueueCapacity)
    else
        LinkedBlockingQueue<AudioChunk>()
    private val audioBufferPool = AudioBufferPool(AUDIO_BUFFER_POOL_LIMIT, MIN_POOLED_AUDIO_BUFFER_SIZE)

    @Volatile
    private var isRunning = true

    @Volatile
    private var currentGain: Float = gain

    fun setVolume(gain: Float) {
        currentGain = gain
        val track = audioTrack
        if (track != null) {
            try {
                val hwGain = gain.coerceAtMost(1.0f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    track.setVolume(hwGain)
                } else {
                    @Suppress("DEPRECATION")
                    track.setStereoVolume(hwGain, hwGain)
                }
            } catch (e: Exception) {
                AppLog.e("Failed to set volume on AudioTrack", e)
            }
        }
    }

    /**
     * Soft limiter for boosted voice: above the knee, peaks are rounded off instead of cut flat.
     * Prompts arrive close to full scale, so a +100 to +200 % boost clipped hard on every syllable.
     */
    private fun limit(sample: Int): Int {
        val magnitude = kotlin.math.abs(sample)
        if (magnitude <= LIMIT_KNEE) return sample
        val room = (32767 - LIMIT_KNEE).toDouble()
        val shaped = LIMIT_KNEE + room * kotlin.math.tanh((magnitude - LIMIT_KNEE) / room)
        return if (sample < 0) -shaped.toInt() else shaped.toInt()
    }

    private fun applyGain(buffer: ByteArray, size: Int) {
        if (currentGain <= 1.0f) return
        for (i in 0 until size - 1 step 2) {
            val low = buffer[i].toInt() and 0xFF
            val high = buffer[i + 1].toInt() // High byte handles sign
            val sample = (high shl 8) or low
            val modifiedSample = limit((sample * currentGain).toInt())
            buffer[i] = (modifiedSample and 0xFF).toByte()
            buffer[i + 1] = (modifiedSample shr 8).toByte()
        }
    }

    // Track frames written for better draining
    private var framesWritten: Long = 0
    private val bytesPerFrame: Int = channelCount * (if (bitDepth == 16) 2 else 1)
    private val jitterGate: MediaJitterGate
    @Volatile private var lastWriteMs = 0L

    /**
     * The voice asked at 16 kHz (see GuidanceRate) is brought to 48 kHz here rather than by the
     * car. Asked at 48 kHz, as the car's own Android Auto does, it is played as it comes.
     */
    private val voiceSettings = if (!isAac && sampleRateInHz == 16_000 && channelCount == 1 && bitDepth == 16)
        com.andrerinas.openheadunit.App.instance?.let { app -> com.andrerinas.openheadunit.App.provide(app).settings } else null
    private val upsampler: VoiceUpsampler? =
        if (!isAac && sampleRateInHz == 16_000 && channelCount == 1 && bitDepth == 16)
            VoiceUpsampler.create(voiceSettings?.voiceEnhancement ?: 0) else null
    /** Optional clarity filter and headroom for that voice, read when the prompt starts. */
    private val voiceClarity: VoiceClarity? = voiceSettings?.let {
        VoiceClarity(16_000, it.voiceClarity, it.voiceHeadroomDb)
    }?.takeIf { upsampler != null && it.active }
    private var upsampleIn = ShortArray(0)
    private var upsampleOut = ShortArray(0)
    private var upsampleBytes = ByteArray(0)

    /** The chunk at 48 kHz, in a reused buffer; returns its size in bytes. */
    private fun upsample(buffer: ByteArray, size: Int, upsampler: VoiceUpsampler): Int {
        val samples = size / 2
        if (upsampleIn.size < samples) upsampleIn = ShortArray(samples)
        val room = samples * 3 + VoiceUpsampler.MAX_EXTRA
        if (upsampleOut.size < room) upsampleOut = ShortArray(room)
        if (upsampleBytes.size < room * 2) upsampleBytes = ByteArray(room * 2)
        for (i in 0 until samples) {
            val idx = i shl 1
            upsampleIn[i] = ((buffer[idx].toInt() and 0xFF) or (buffer[idx + 1].toInt() shl 8)).toShort()
        }
        val produced = upsampler.process(upsampleIn, samples, upsampleOut)
        for (i in 0 until produced) {
            val s = upsampleOut[i].toInt()
            val idx = i shl 1
            upsampleBytes[idx] = (s and 0xFF).toByte()
            upsampleBytes[idx + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return produced * 2
    }

    /** The voice as the phone sent it, kept to compare with what the speakers play. */
    private val voiceCapture: VoiceCapture? =
        // Kept only when asked for over ADB, at either rate the voice can come at.
        if (!isAac && (channelId == Channel.ID_AU1 || channelId == Channel.ID_AU2) && VoiceCapture.forced)
            VoiceCapture.open(Channel.name(channelId), sampleRateInHz, channelCount)
        else null

    init {
        this.name = "AudioPlaybackThread"
        val plan = if (mediaBufferMillis > 0) {
            val channelConfig =
                if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val dataFormat =
                if (bitDepth == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_8BIT
            val minBuffer = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, dataFormat)
            MediaAudioBuffer.plan(
                isMedia = true,
                sampleRate = sampleRateInHz,
                channels = channelCount,
                minBufferBytes = minBuffer.coerceAtLeast(0),
                mediaMillis = mediaBufferMillis,
            )
        } else {
            null
        }

        audioTrack = createAudioTrack(
            stream,
            if (upsampler != null) 48_000 else sampleRateInHz,
            bitDepth,
            channelCount,
            audioLatencyMultiplier,
            plan?.trackBufferBytes ?: 0,
        )

        val computedStartBytes = run {
            val track = audioTrack
            val mediaPlan = plan
            if (mediaPlan != null && track != null) {
                val capacity = runCatching { track.bufferSizeInFrames * bytesPerFrame }
                    .getOrDefault(mediaPlan.trackBufferBytes)
                MediaAudioBuffer.startBytesFor(
                    mediaPlan.startBytes,
                    capacity,
                    writeChunkBytes = if (isAac) 4096 else 2048,
                )
            } else {
                0
            }
        }
        jitterGate = MediaJitterGate(computedStartBytes)

        setVolume(gain)
        audioTrack?.let { track ->
            attachHwDspEqualizerQuietly(track.audioSessionId)
            if (jitterGate.started) {
                track.play()
            } else {
                AppLog.i(
                    "Media audio jitter: delaying play until ${jitterGate.startBytes}B " +
                        "(~${mediaBufferMillis}ms) buffered",
                )
            }
        }

        if (isAac) {
            initDecoder(sampleRateInHz, channelCount)
        }

        this.start()
    }

    private fun initDecoder(sampleRate: Int, channels: Int) {
        try {
            val mime = "audio/mp4a-latm"
            val format = MediaFormat.createAudioFormat(mime, sampleRate, channels)
            format.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)

            // CSD for RAW AAC-LC (AudioSpecificConfig)
            val csd = makeAacCsd(sampleRate, channels)
            format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd))

            decoder = MediaCodec.createDecoderByType(mime)
            decoder?.configure(format, null, null, 0)
            decoder?.start()
            AppLog.i("AAC Decoder started for $sampleRate Hz, $channels channels (Sync)")
        } catch (e: Exception) {
            AppLog.e("Failed to init AAC decoder", e)
            runCatching { decoder?.release() }
            decoder = null
        }
    }

    private fun writeToTrack(buffer: ByteArray, size: Int) {
        if (!isRunning) return
        applyGain(buffer, size)
        val track = audioTrack ?: return
        if (android.os.SystemClock.elapsedRealtime() < silencedUntilMs) {
            // Paused by the driver: what the phone still sends is not played.
            lastWriteMs = android.os.SystemClock.elapsedRealtime()
            return
        }
        val up = upsampler
        voiceClarity?.process(buffer, size)
        if (!isRunning) return
        val result = if (up != null) {
            val bytes = upsample(buffer, size, up)
            track.write(upsampleBytes, 0, bytes)
        } else {
            track.write(buffer, 0, size)
        }
        if (result > 0) {
            lastWriteMs = android.os.SystemClock.elapsedRealtime()
            framesWritten += result / bytesPerFrame
            if (!jitterGate.started) {
                synchronized(trackLock) {
                    if (isRunning && !musicTrackStopped && jitterGate.onBytesWritten(result)) {
                        track.play()
                        AppLog.i(
                            "Media audio jitter: play() after ${jitterGate.bytesBuffered}B buffered",
                        )
                    }
                }
            }
        }
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        // Drain the queue even after isRunning is set to false
        while (isRunning || dataQueue.isNotEmpty()) {
            try {
                // Use poll to avoid blocking indefinitely if isRunning becomes false
                val chunk = dataQueue.poll(200, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    try {
                        if (isRunning) {
                            if (isAac && decoder != null) {
                                decodeSync(chunk.data, chunk.size)
                            } else {
                                // PCM path - direct write in this high-priority thread
                                writeToTrack(chunk.data, chunk.size)
                            }
                        }
                    } finally {
                        recycleAudioBuffer(chunk.data)
                        onChunkDone?.invoke()
                    }
                }
            } catch (e: InterruptedException) {
                drainQueuedAudio()
                break
            } catch (e: Exception) {
                AppLog.e("Error in AudioTrackWrapper run loop", e)
                isRunning = false
            }
        }
        cleanup()
        AppLog.i("AudioTrackWrapper thread finished.")
    }

    private fun decodeSync(inputData: ByteArray, size: Int) {
        if (!isRunning) return
        val dec = this.decoder ?: return
        try {
            var queued = false
            var attempt = 0
            while (isRunning && attempt < AAC_INPUT_MAX_ATTEMPTS) {
                attempt++
                val inputIndex = dec.dequeueInputBuffer(AAC_INPUT_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        dec.getInputBuffer(inputIndex)
                    } else {
                        @Suppress("DEPRECATION")
                        dec.inputBuffers[inputIndex]
                    }
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        inputBuffer.put(inputData, 0, size)
                        dec.queueInputBuffer(inputIndex, 0, size, 0, 0)
                        queued = true
                    }
                    break
                } else {
                    drainDecoderOutputs(dec, firstTimeoutUs = 5_000L)
                }
            }
            if (!queued) {
                if (isRunning) AppLog.w("AAC Input Buffer timeout - dropping frame")
                return
            }
            drainDecoderOutputs(dec, firstTimeoutUs = AAC_OUTPUT_FIRST_TIMEOUT_US)
        } catch (e: Exception) {
            AppLog.e("Error in decodeSync", e)
        }
    }

    private fun drainDecoderOutputs(dec: MediaCodec, firstTimeoutUs: Long) {
        var timeoutUs = firstTimeoutUs
        var formatChanges = 0
        while (isRunning) {
            val outputIndex = dec.dequeueOutputBuffer(codecBufferInfo, timeoutUs)
            when {
                outputIndex >= 0 -> {
                    try {
                        val outputBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            dec.getOutputBuffer(outputIndex)
                        } else {
                            @Suppress("DEPRECATION")
                            dec.outputBuffers[outputIndex]
                        }
                        val outSize = codecBufferInfo.size
                        if (outputBuffer != null && outSize > 0) {
                            val chunk = audioBufferPool.copyOf(outputBuffer, codecBufferInfo.offset, outSize)
                            try {
                                writeToTrack(chunk, outSize)
                            } finally {
                                audioBufferPool.recycle(chunk)
                            }
                        }
                    } finally {
                        dec.releaseOutputBuffer(outputIndex, false)
                    }
                    timeoutUs = 0L
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    AppLog.i("AAC Output Format Changed: ${dec.outputFormat}")
                    if (++formatChanges > AAC_MAX_FORMAT_CHANGES) break
                }
                outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                else -> break
            }
        }
    }

    private fun makeAacCsd(sampleRate: Int, channelCount: Int): ByteArray {
        val sampleRateIndex = getFrequencyIndex(sampleRate)
        val audioObjectType = 2 // AAC-LC

        // Correct packing: [AOT:5][FreqIdx:4][ChanCfg:4][...padding:3]
        val config = ((audioObjectType and 0x1F) shl 11) or
                     ((sampleRateIndex and 0x0F) shl 7) or
                     ((channelCount and 0x0F) shl 3)

        return byteArrayOf(
            ((config shr 8) and 0xFF).toByte(),
            (config and 0xFF).toByte()
        )
    }

    private fun getFrequencyIndex(sampleRate: Int): Int {
        return when (sampleRate) {
            96000 -> 0
            88200 -> 1
            64000 -> 2
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            12000 -> 9
            11025 -> 10
            8000  -> 11
            7350  -> 12
            else  -> 4 // Default 44100
        }
    }

    private fun createAudioTrack(
        stream: Int,
        sampleRateInHz: Int,
        bitDepth: Int,
        channelCount: Int,
        multiplier: Int,
        mediaTrackBytes: Int = 0,
    ): AudioTrack {
        val channelConfig =
            if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val dataFormat =
            if (bitDepth == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_8BIT

        val minBufferSize = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, dataFormat)
        val fallbackBytes = maxOf(sampleRateInHz * channelCount * (if (bitDepth == 16) 2 else 1) / 10, 4096)
        val bufferSize = when {
            mediaTrackBytes > 0 -> maxOf(if (minBufferSize > 0) minBufferSize * 2 else 0, mediaTrackBytes)
            else -> if (minBufferSize > 0) minBufferSize * multiplier else fallbackBytes
        }

        AppLog.i("Audio stream: $stream buffer size: $bufferSize (min: $minBufferSize) sampleRateInHz: $sampleRateInHz channelCount: $channelCount")

        // AllGo uses assistant attributes for its voice output and guidance for navigation.
        // Both are untagged so speech can be heard while another source is selected.
        val speech = channelId == Channel.ID_AU1 || channelId == Channel.ID_AU2
        if ((assistantPlayback || (speech && SpeechRoute.navigationChannel)) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val usage = if (assistantPlayback) AudioAttributes.USAGE_ASSISTANT
                else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            return AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRateInHz)
                        .setChannelMask(channelConfig)
                        .setEncoding(dataFormat)
                        .build()
                )
                // As the car's own Android Auto plays prompts: 48 kHz (from the phone, or converted
                // by this wrapper when it was asked for 16 kHz) on a normal mixer track with a
                // ~210 ms buffer. A small buffer became a fast track, which the car resampled from
                // 16 kHz with its basic converter (measured 2026-10-30: AllGo 48 kHz, flags 0,
                // 10240 frames, its 0x5000-byte buffer; DiAuto 16 kHz, fast, 3104).
                .setBufferSizeInBytes(maxOf(bufferSize, sampleRateInHz * channelCount * 2 * 210 / 1000))
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
                    }
                }
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val (usage, contentType) = when (stream) {
                AudioManager.STREAM_NOTIFICATION -> Pair(
                    AudioAttributes.USAGE_NOTIFICATION,
                    AudioAttributes.CONTENT_TYPE_SONIFICATION
                )
                AudioManager.STREAM_VOICE_CALL -> Pair(
                    AudioAttributes.USAGE_VOICE_COMMUNICATION,
                    AudioAttributes.CONTENT_TYPE_SPEECH
                )
                else -> Pair(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.CONTENT_TYPE_MUSIC
                )
            }

            val attrBuilder = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .setLegacyStreamType(stream)
            // Tag every AA sink (media, Gemini/AU1, nav/notification/AU2) as Android Auto
            // (70) so the SAIC amp routes hybrid speech PCM as well as Wi‑Fi media.
            SaicCarAudioSource.attachSourceType(
                attrBuilder,
                SaicCarAudioSource.SRC_ANDROID_AUTO,
            )
            val audioAttributes = attrBuilder.build()

            val audioFormat = AudioFormat.Builder()
                .setSampleRate(sampleRateInHz)
                .setChannelMask(channelConfig)
                .setEncoding(dataFormat)
                .build()

            val wantLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                channelId == Channel.ID_AUD && mediaTrackBytes == 0 && !attachHwDspEqualizer
            val track = if (wantLowLatency) {
                try {
                    AudioTrack.Builder()
                        .setAudioAttributes(audioAttributes)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufferSize)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                } catch (e: Exception) {
                    AppLog.w("AudioTrackWrapper: LOW_LATENCY rejected (${e.message}), falling back to default")
                    AudioTrack.Builder()
                        .setAudioAttributes(audioAttributes)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }
            } else {
                AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }
            AppLog.i(
                "AudioTrack created: channel=$channelId bufferFrames=${track.bufferSizeInFrames} " +
                    "perfMode=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) track.performanceMode else -1}"
            )
            track
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                stream,
                sampleRateInHz,
                channelConfig,
                dataFormat,
                bufferSize,
                AudioTrack.MODE_STREAM
            )
        }
    }

    private fun attachHwDspEqualizerQuietly(sessionId: Int) {
        if (!attachHwDspEqualizer) return
        if (sessionId != AudioManager.AUDIO_SESSION_ID_GENERATE && sessionId > 0) {
            try {
                equalizer?.release()
                val eq = Equalizer(0, sessionId)
                eq.enabled = true
                equalizer = eq
                AppLog.i("Attached dummy Equalizer to audioSessionId $sessionId to trigger HW DSP")
            } catch (t: Throwable) {
                // Ignore if Equalizer or AudioEffect is unsupported on device
            }
        }
    }

    fun write(buffer: ByteArray, offset: Int, size: Int) {
        if (!isRunning) {
            onChunkDone?.invoke()
            return
        }

        voiceCapture?.add(buffer, offset, size)
        var data: ByteArray? = null
        try {
            data = obtainAudioBuffer(size)
            System.arraycopy(buffer, offset, data, 0, size)
            val success = dataQueue.offer(AudioChunk(data, size))
            if (!success) {
                recycleAudioBuffer(data)
                onChunkDone?.invoke()
                AppLog.w("Audio queue is full, dropping audio frame to prevent stalling")
            }
        } catch (e: InterruptedException) {
            data?.let { recycleAudioBuffer(it) }
            onChunkDone?.invoke()
            Thread.currentThread().interrupt()
            AppLog.w("Interrupted while putting audio data to queue")
        }
    }

    fun setGain(gain: Float) {
        if (AppLog.LOG_DEBUG) AppLog.d("AudioTrackWrapper: updating gain to $gain")
        setVolume(gain)
    }

    /**
     * Drops the audio of the previous track still queued here and in the AudioTrack (about 1–2 s
     * with the Wi-Fi jitter buffer), so a skipped-to track is heard as soon as the phone sends it.
     */
    private val trackLock = Any()

    fun flushForTrackChange() {
        synchronized(trackLock) {
            if (!isRunning || musicTrackStopped) return
            drainQueuedAudio()
            val track = audioTrack ?: return
            try {
                when (jitterGate.planFlush(track.playState == AudioTrack.PLAYSTATE_PLAYING)) {
                    MediaJitterGate.FlushAction.PAUSE_FLUSH_AND_REBUFFER -> {
                        track.pause()
                        track.flush()
                        jitterGate.onFlushedForRebuffer()
                        AppLog.i("AudioTrackWrapper: flushed buffered audio (re-buffering ${jitterGate.startBytes}B)")
                    }
                    MediaJitterGate.FlushAction.PAUSE_FLUSH_AND_PLAY -> {
                        track.pause()
                        track.flush()
                        track.play()
                        AppLog.i("AudioTrackWrapper: flushed the previous track's buffered audio")
                    }
                    MediaJitterGate.FlushAction.FLUSH_PREBUFFER -> {
                        track.flush()
                        jitterGate.onPrebufferFlushed()
                        AppLog.i("AudioTrackWrapper: flushed pre-buffered audio (re-buffering ${jitterGate.startBytes}B)")
                    }
                    MediaJitterGate.FlushAction.NONE -> Unit
                }
            } catch (e: Exception) {
                AppLog.w("AudioTrackWrapper: flush for track change failed: ${e.message}")
            }
        }
    }

    @Volatile private var silencedUntilMs = 0L

    /**
     * Pause heard at once: some phones and players keep sending the music for several seconds after
     * a pause (a fade, or a slow stop), heard as a ~4 s delay. That audio is dropped until [ms] have
     * passed, the stream stops, or [unsilence] is called for play.
     */
    fun silenceFor(ms: Long) {
        silencedUntilMs = android.os.SystemClock.elapsedRealtime() + ms
    }

    fun unsilence() {
        silencedUntilMs = 0L
    }

    fun isSilenced(): Boolean = android.os.SystemClock.elapsedRealtime() < silencedUntilMs

    /** The phone is still sending this stream (audio written in the last few hundred ms). */
    fun isReceivingAudio(): Boolean =
        android.os.SystemClock.elapsedRealtime() - lastWriteMs < RECEIVING_WINDOW_MS

    /**
     * Music is playing on this stream, for the pause key: audio written in the last few seconds.
     * Over Wi-Fi the phone can send the music in bursts, so the last write may be well over
     * [RECEIVING_WINDOW_MS] old while the music plays on from the buffers; that read as "not
     * playing" and the pause cut was skipped (issue #3, SWI173).
     */
    fun isPlayingMusic(): Boolean =
        android.os.SystemClock.elapsedRealtime() - lastWriteMs < PLAYING_WINDOW_MS

    fun stopPlayback() {
        isRunning = false
        if (channelId == Channel.ID_AUD) {
            synchronized(trackLock) {
                if (!musicTrackStopped) {
                    musicTrackStopped = true
                    audioTrack?.let { track ->
                        runCatching {
                            track.pause()
                            track.flush()
                            track.stop()
                        }.onFailure { AppLog.e("Error stopping music audio track", it) }
                    }
                }
            }
        }
        this.interrupt()
    }

    private fun cleanup() {
        // Clear any stale interrupt flag left by stopPlayback() so voice/guidance drain is never
        // aborted prematurely.
        Thread.interrupted()
        isRunning = false
        voiceCapture?.close()
        upsampler?.close()
        // Always drain queued audio so onChunkDone/MediaAck is never leaked on ID_AUD.
        drainQueuedAudio()
        audioBufferPool.clear()

        // 1. Stop and release the synchronous AAC decoder (only accessed on this thread).
        val dec = decoder
        decoder = null
        if (dec != null) {
            runCatching { dec.stop() }.onFailure { AppLog.e("Error stopping audio decoder", it) }
            runCatching { dec.release() }.onFailure { AppLog.e("Error releasing audio decoder", it) }
        }

        if (channelId == Channel.ID_AUD) {
            synchronized(trackLock) {
                if (!musicTrackStopped) {
                    musicTrackStopped = true
                    audioTrack?.let { track ->
                        try {
                            track.pause()
                            track.flush()
                            track.stop()
                        } catch (e: Exception) {
                            AppLog.e("Error stopping music audio track", e)
                        }
                    }
                }
            }
        } else {
            // 2. Stop the AudioTrack: voice/guidance (ID_AU1/ID_AU2) drains gracefully via stop()
            // so the last syllable is never clipped.
            val track = synchronized(trackLock) { audioTrack }
            if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    track.stop()

                    // Wait for the AudioTrack hardware buffer to drain.
                    // Especially important on older devices (KitKat etc.).
                    var lastPos = -1
                    var stagnantCount = 0
                    val startTime = System.currentTimeMillis()
                    while (System.currentTimeMillis() - startTime < 2500) {
                        val pos = track.playbackHeadPosition
                        if (framesWritten > 0 && pos >= framesWritten) break
                        if (pos == lastPos && pos > 0) {
                            stagnantCount++
                            if (stagnantCount >= 3) break
                        } else {
                            lastPos = pos
                            stagnantCount = 0
                        }
                        Thread.sleep(100)
                    }
                } catch (e: Exception) {
                    AppLog.e("Error during audio track cleanup", e)
                }
            }
        }

        // 3. Release Equalizer & AudioTrack
        synchronized(trackLock) {
            try {
                equalizer?.release()
                equalizer = null
            } catch (_: Exception) {}
            try {
                audioTrack?.release()
            } catch (e: Exception) {
                AppLog.e("Error releasing audio track", e)
            }
        }
    }

    private fun obtainAudioBuffer(size: Int): ByteArray = audioBufferPool.obtain(size)

    private fun recycleAudioBuffer(buffer: ByteArray) = audioBufferPool.recycle(buffer)

    private fun drainQueuedAudio() {
        while (true) {
            val chunk = dataQueue.poll() ?: break
            recycleAudioBuffer(chunk.data)
            onChunkDone?.invoke()
        }
    }
}
