package com.mg4play.carplay.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import com.mg4play.carplay.protocol.airplay.VideoCodec
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MG4-native hardware video decoder for CarPlay screen streams (H.264 primary, H.265 fallback).
 *
 * Key MG4 MT2712 optimizations ported from MG4Link:
 * - Applies `enableDecNoReorder=1` on `OMX.MTK.VIDEO.DECODER*` (API < 30) **only** when the
 *   parsed H.264 SPS proves zero frame reordering ([DecoderConfigLadder.isZeroReorderH264]),
 *   recreating a fresh [MediaCodec] per ladder tier so a rejected key never poisons fallback.
 * - Uses macroblock-aligned `KEY_MAX_INPUT_SIZE` ([CodecInputSizePolicy]) instead of over-sized
 *   8 MB buffers on the 1 GB/2 GB MT2712 graphics pool.
 * - Never sets `KEY_PRIORITY` or `KEY_OPERATING_RATE` (rejected with error -1010 on MT2712).
 * - Suppresses pre-IDR frames cleanly (up to 3,000 ms keyframe-wait window) so MT2712 never
 *   flashes green macroblocks before the first IDR arrives.
 * - Runs on a single dedicated worker thread at [Process.THREAD_PRIORITY_URGENT_DISPLAY].
 */
class Mg4CarPlayVideoDecoder(
    private val streamType: Int,
    initialSurface: Surface?,
    private val defaultWidth: Int = 1280,
    private val defaultHeight: Int = 720,
    private val requestKeyFrame: () -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {

    private val queue = VideoDecodeQueue()
    private val referenceChain = VideoReferenceChain()
    private val bufferInfo = MediaCodec.BufferInfo()

    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    private var outputSurface: Surface? = initialSurface
    private var lastConfig: VideoJob.Config? = null
    private var configuredWidth: Int = defaultWidth
    private var configuredHeight: Int = defaultHeight
    private var renderedFirstFrame = false
    private var waitingForFirstIdrSinceNs = 0L
    private var lastKeyFrameRequestNs = 0L

    private val worker = Thread(::runLoop, "mg4play-video-$streamType").apply {
        isDaemon = true
        start()
    }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.offer(VideoJob.Config(codec, codecData.copyOf()))
    }

    fun submit(naluBytes: ByteArray) {
        queue.offer(VideoJob.Frame(naluBytes))
    }

    fun setSurface(surface: Surface?) {
        if (surface == null && running && Thread.currentThread() !== worker) {
            val latch = CountDownLatch(1)
            queue.offer(VideoJob.SurfaceChanged(null, latch))
            runCatching { latch.await(CLOSE_JOIN_MS, TimeUnit.MILLISECONDS) }
            return
        }
        queue.offer(VideoJob.SurfaceChanged(surface))
    }

    override fun close() {
        running = false
        worker.interrupt()
        if (Thread.currentThread() !== worker) {
            runCatching { worker.join(CLOSE_JOIN_MS) }
        }
        releaseDecoder()
    }

    private fun runLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        try {
            while (running) {
                val job = queue.poll(POLL_TIMEOUT_MS)
                try {
                    when (job) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> handleFrame(job)
                        is VideoJob.SurfaceChanged -> {
                            try {
                                changeSurface(job.surface)
                            } finally {
                                job.ack?.countDown()
                            }
                        }
                        is VideoJob.Resync -> recover("video queue overflow")
                        null -> Unit
                    }
                    decoder?.let(::drainOutput)
                    checkKeyFrameWait()
                } catch (error: Exception) {
                    if (running) {
                        Log.e(TAG, "Video decoder failure on job=${job?.javaClass?.simpleName}", error)
                        onDiagnostic("video decoder error ${error.javaClass.simpleName}; requesting keyframe")
                        releaseDecoder()
                        referenceChain.reset()
                        waitingForFirstIdrSinceNs = System.nanoTime()
                        requestKeyFrameIfDue()
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Worker stopped.
        } finally {
            releaseDecoder()
        }
    }

    private fun handleFrame(job: VideoJob.Frame) {
        val now = System.nanoTime()
        if (now - job.receivedNs > MAX_FRAME_AGE_NS) {
            queue.discardFrames()
            recover("video backlog exceeded 250 ms")
            return
        }
        val config = lastConfig ?: return
        if (outputSurface == null) return
        val annexB = MediaCodecSupport.toAnnexB(job.nalus)
        if (annexB.isEmpty()) {
            recover("invalid video access unit")
            return
        }
        if (!referenceChain.accepts(annexB, config.codec)) {
            requestKeyFrameIfDue()
            return
        }
        if (decoder == null) {
            configureDecoder(config)
        }
        val codec = decoder ?: return
        val inputIndex = VideoInputPump.acquire(
            running = { running },
            drain = { drainOutput(codec) },
            dequeue = { codec.dequeueInputBuffer(INPUT_TIMEOUT_US) },
        )
        if (inputIndex < 0) {
            recover("video decoder input stalled")
            return
        }
        val input = codec.getInputBuffer(inputIndex)
        if (input == null || annexB.size > input.remaining()) {
            runCatching { codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0) }
            recover("video frame (${annexB.size} B) exceeded codec input capacity")
            return
        }
        input.clear()
        input.put(annexB)
        codec.queueInputBuffer(inputIndex, 0, annexB.size, now / 1_000L, 0)
        referenceChain.onQueued()
        waitingForFirstIdrSinceNs = 0L
        drainOutput(codec)
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            return
        }
        lastConfig = config
        releaseDecoder()
        referenceChain.reset()
        waitingForFirstIdrSinceNs = System.nanoTime()
        renderedFirstFrame = false

        val surface = outputSurface ?: return
        val mime = if (config.codec == VideoCodec.H265) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        val csd: List<ByteArray>
        var zeroReorder = false
        var width = defaultWidth
        var height = defaultHeight

        if (config.codec == VideoCodec.H265) {
            val hevcCsd = MediaCodecSupport.hevcCodecSpecificData(config.codecData)
            csd = if (hevcCsd.isNotEmpty()) listOf(hevcCsd) else emptyList()
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(config.codecData)
            val parsedSps = if (sps.isNotEmpty()) {
                ParameterSetInspector.parseH264Sps(sps, 0, sps.size)
            } else {
                null
            }
            if (parsedSps != null) {
                if (parsedSps.width > 0 && parsedSps.height > 0) {
                    width = parsedSps.width
                    height = parsedSps.height
                }
                zeroReorder = DecoderConfigLadder.isZeroReorderH264(parsedSps)
                Log.i(TAG, "H.264 SPS: $parsedSps zeroReorder=$zeroReorder")
            }
            csd = listOfNotNull(
                sps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
                pps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
            )
        }

        configuredWidth = width
        configuredHeight = height
        val cap = if (config.codec == VideoCodec.H265) MAX_INPUT_SIZE_HEVC else MAX_INPUT_SIZE_H264
        val maxInputSize = CodecInputSizePolicy.maxInputSizeFor(width, height, cap)

        val probeCodec = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull()
        val codecName = probeCodec?.name ?: ""
        val advertisesLowLatency = probeCodec != null &&
            Build.VERSION.SDK_INT >= DecoderConfigLadder.LOW_LATENCY_API &&
            runCatching {
                probeCodec.codecInfo.getCapabilitiesForType(mime)
                    .isFeatureSupported(DecoderConfigLadder.KEY_LOW_LATENCY)
            }.getOrDefault(false)
        runCatching { probeCodec?.release() }

        val tiers = DecoderConfigLadder.tiers(
            codecName = codecName,
            sdkInt = Build.VERSION.SDK_INT,
            advertisesLowLatencyFeature = advertisesLowLatency,
            lowLatencyRequested = advertisesLowLatency,
            mtkNoReorder = zeroReorder,
        )

        var configured: MediaCodec? = null
        var chosenTier = ""
        for (tier in tiers) {
            configured = tryConfigureTier(mime, width, height, maxInputSize, csd, surface, codecName, tier)
            if (configured != null) {
                chosenTier = tier.label
                break
            }
        }
        if (configured == null) {
            val software = findSoftwareDecoderName(mime)
            if (software != null) {
                configured = tryConfigureTier(
                    mime,
                    width,
                    height,
                    maxInputSize,
                    csd,
                    surface,
                    software,
                    DecoderConfigLadder.NO_OPTIONAL_KEYS,
                )
                if (configured != null) chosenTier = "software:$software"
            }
        }

        decoder = configured
        if (configured != null) {
            val summary = "decoder=${configured.name} tier=$chosenTier mime=$mime ${width}x$height maxIn=$maxInputSize"
            Log.i(TAG, summary)
            onDiagnostic(summary)
        } else {
            Log.e(TAG, "Video decoder configuration failed for $mime ${width}x$height")
            onDiagnostic("decoder configure failed mime=$mime ${width}x$height")
        }
    }

    private fun tryConfigureTier(
        mime: String,
        width: Int,
        height: Int,
        maxInputSize: Int,
        csd: List<ByteArray>,
        surface: Surface,
        preferredCodecName: String,
        tier: DecoderConfigLadder.Tier,
    ): MediaCodec? {
        var candidate: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                for ((key, value) in tier.integerKeys) {
                    setInteger(key, value)
                }
                csd.forEachIndexed { idx, bytes -> setByteBuffer("csd-$idx", ByteBuffer.wrap(bytes)) }
            }
            candidate = if (preferredCodecName.isNotEmpty()) {
                MediaCodec.createByCodecName(preferredCodecName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            candidate.configure(format, surface, null, 0)
            candidate.start()
            candidate
        } catch (error: Exception) {
            runCatching { candidate?.release() }
            Log.w(TAG, "Video tier '${tier.label}' rejected on '$preferredCodecName': ${error.message}")
            null
        }
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                if (info.isEncoder || mime !in info.supportedTypes) return@firstOrNull false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
            }?.name
        }.getOrNull()
    }

    private fun changeSurface(surface: Surface?) {
        if (outputSurface === surface) return
        outputSurface = surface
        if (surface == null) {
            releaseDecoder()
            Log.i(TAG, "Video decoder detached from surface (stream=$streamType)")
            return
        }
        val active = decoder
        if (active != null) {
            try {
                active.setOutputSurface(surface)
                Log.i(TAG, "Video decoder switched output surface cleanly (stream=$streamType)")
                requestKeyFrameIfDue()
                return
            } catch (error: Exception) {
                Log.w(TAG, "setOutputSurface failed, reconfiguring decoder: ${error.message}")
            }
        }
        releaseDecoder()
        lastConfig?.let { config ->
            lastConfig = null
            configureDecoder(config)
            requestKeyFrameIfDue()
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        while (running) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.i(TAG, "Video output format changed: ${codec.outputFormat}")
                }
                outIndex >= 0 -> {
                    val render = outputSurface != null
                    codec.releaseOutputBuffer(outIndex, render)
                    if (render && !renderedFirstFrame) {
                        renderedFirstFrame = true
                        onDiagnostic("first frame rendered")
                        onFirstFrameRendered()
                    }
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun checkKeyFrameWait() {
        if (!referenceChain.needsKeyFrame || lastConfig == null || outputSurface == null) return
        requestKeyFrameIfDue()
        val waitedSince = waitingForFirstIdrSinceNs
        if (waitedSince != 0L && System.nanoTime() - waitedSince >= PRE_IDR_SUPPRESSION_NS) {
            // Reset timer and ask again rather than flushing green macroblocks.
            waitingForFirstIdrSinceNs = System.nanoTime()
            Log.w(TAG, "Still awaiting IDR after 3000 ms (stream=$streamType); re-requesting keyframe")
            requestKeyFrame()
        }
    }

    private fun recover(reason: String) {
        Log.w(TAG, "Video recovery (stream=$streamType): $reason")
        onDiagnostic("recovery: $reason")
        releaseDecoder()
        referenceChain.reset()
        waitingForFirstIdrSinceNs = System.nanoTime()
        requestKeyFrameIfDue()
    }

    private fun requestKeyFrameIfDue() {
        val now = System.nanoTime()
        if (lastKeyFrameRequestNs != 0L && now - lastKeyFrameRequestNs < KEYFRAME_COOLDOWN_NS) return
        lastKeyFrameRequestNs = now
        requestKeyFrame()
    }

    @Synchronized
    private fun releaseDecoder() {
        val active = decoder
        decoder = null
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
    }

    companion object {
        private const val TAG = "MG4PlayVideo"
        private const val POLL_TIMEOUT_MS = 5L
        private const val CLOSE_JOIN_MS = 500L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MAX_FRAME_AGE_NS = 250_000_000L
        private const val KEYFRAME_COOLDOWN_NS = 1_000_000_000L
        private const val PRE_IDR_SUPPRESSION_NS = 3_000_000_000L
        private const val MAX_INPUT_SIZE_H264 = 2 * 1024 * 1024
        private const val MAX_INPUT_SIZE_HEVC = 4 * 1024 * 1024
        private val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}
