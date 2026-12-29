package com.andrerinas.openheadunit.decoder

/**
 * Jitter buffer sizing for the AA MEDIA channel when music rides Wi‑Fi with video.
 * MG4/SWI69 wireless often delivers media in bursts separated by 400–600 ms; music needs a
 * start buffer that outlasts those gaps. Speech / navigation keep the low-latency path.
 *
 * Higher presets (1250 / 1500) are for trying Wi‑Fi music without hybrid Bluetooth — more
 * delay, fewer underruns when SoftAP is busy with video.
 */
object MediaAudioBuffer {
    const val MIN_MILLIS = 0
    const val DEFAULT_MILLIS = 1000
    val presets = listOf(MIN_MILLIS, 200, 500, 750, DEFAULT_MILLIS, 1250, 1500)

    private const val HEADROOM_MILLIS = 200
    private const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
    private const val MIN_START_BUFFER_BYTES = 4 * 1024

    fun sanitize(millis: Int): Int = millis.takeIf { it in presets } ?: DEFAULT_MILLIS

    data class Plan(val trackBufferBytes: Int, val startBytes: Int)

    fun plan(
        isMedia: Boolean,
        sampleRate: Int,
        channels: Int,
        minBufferBytes: Int,
        mediaMillis: Int,
    ): Plan {
        val lowLatency = Plan(
            trackBufferBytes = maxOf(minBufferBytes * 4, MIN_TRACK_BUFFER_BYTES),
            startBytes = maxOf(minBufferBytes, MIN_START_BUFFER_BYTES),
        )
        if (!isMedia || mediaMillis <= 0) return lowLatency
        val sanitized = sanitize(mediaMillis)
        val headroom = if (sanitized < 500) 100 else HEADROOM_MILLIS
        val bytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
        val start = (bytesPerSecond * sanitized / 1000).toInt()
        val capacity = (bytesPerSecond * (sanitized + headroom) / 1000).toInt()
        return Plan(
            trackBufferBytes = maxOf(capacity, lowLatency.trackBufferBytes),
            startBytes = maxOf(start, lowLatency.startBytes),
        )
    }

    fun startBytesFor(plannedStartBytes: Int, actualCapacityBytes: Int, writeChunkBytes: Int): Int {
        if (actualCapacityBytes <= 0) return plannedStartBytes
        return minOf(plannedStartBytes, actualCapacityBytes - writeChunkBytes)
            .coerceAtLeast(writeChunkBytes)
    }
}

internal class MediaJitterGate(val startBytes: Int) {
    enum class FlushAction {
        PAUSE_FLUSH_AND_REBUFFER,
        PAUSE_FLUSH_AND_PLAY,
        FLUSH_PREBUFFER,
        NONE,
    }

    @Volatile
    var started: Boolean = startBytes <= 0
        private set

    var bytesBuffered: Int = 0
        private set

    fun onBytesWritten(bytes: Int): Boolean {
        if (started || bytes <= 0) return false
        bytesBuffered += bytes
        if (bytesBuffered >= startBytes) {
            started = true
            return true
        }
        return false
    }

    fun planFlush(trackPlaying: Boolean): FlushAction = when {
        started && trackPlaying ->
            if (startBytes > 0) FlushAction.PAUSE_FLUSH_AND_REBUFFER else FlushAction.PAUSE_FLUSH_AND_PLAY
        !started && bytesBuffered > 0 -> FlushAction.FLUSH_PREBUFFER
        else -> FlushAction.NONE
    }

    fun onFlushedForRebuffer() {
        started = false
        bytesBuffered = 0
    }

    fun onPrebufferFlushed() {
        bytesBuffered = 0
    }
}
