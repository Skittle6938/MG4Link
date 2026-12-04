package com.andrerinas.openheadunit.aap

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import java.nio.ByteBuffer

/**
 * The cluster display's stream (#77): the reduced map and guidance Android Auto draws for a car's
 * instrument cluster, decoded and copied into the tile another app lends ([ProjectionTileService],
 * [ClusterBlit]), and kept current while no tile is lent.
 *
 * The phone draws the tile's exact size inside a larger codec frame ([ClusterGeometry]); only that
 * area reaches the tile, pixel for pixel. The decoder renders into the copy's texture for the whole
 * session: lending or taking back a tile never touches the decoder, and a tile lent later gets the
 * last picture at once.
 *
 * Fed on the poll thread with the cluster channel's messages, reassembled as the main stream is
 * ([VideoFragmentAssembler]); frames are rendered by an output thread as they come.
 */
object ClusterVideo {
    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024

    /** The cluster map's corner radius, in the 260 px map's pixels (#86), as Marc chose it. */
    const val CLUSTER_CORNER = 12f

    /** How far in the cluster map's edges fade out by default, in the 260 px map's pixels (#86). */
    const val CLUSTER_FADE = 14f

    /** The fade sizes offered, in the 260 px map's pixels; 0 for none (#86). */
    val FADE_SIZES = listOf(0, 8, 10, 12, 14, 22, 32)

    /** The corner radii offered, in the 260 px map's pixels; 0 for square corners (#86). */
    val CORNER_SIZES = listOf(0, 6, 10, 12, 18, 26)
    private const val TIMEOUT_US = 10_000L

    private val lock = Any()
    private val assembler = VideoFragmentAssembler()
    private val frame = ByteBuffer.allocate(MAX_FRAME_BYTES)

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    @Volatile private var running = false
    private var width = 0
    private var height = 0
    private var layout: ClusterGeometry.Layout? = null
    private var tile: Surface? = null
    /** Copies the phone's picture out of the codec frame into the tile; lives as long as the decoder. */
    private var blit: ClusterBlit? = null
    /** Only when the copy could not be set up: the stream is then decoded into nothing. */
    private var idleTexture: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    /** The phone's last codec configuration (SPS/PPS): a restarted decoder needs it before any frame. */
    private var codecConfig: ByteArray? = null
    /** The frame being assembled is a codec configuration (media indication, no timestamp). */
    private var assemblingConfig = false
    private var failures = 0
    private var retryAfterMs = 0L
    /** Hardware first; after a failure, Android's software decoder. */
    private var useSoftware = false

    /** Told when the stream starts running (outside the lock), so the tile moves to it. */
    @Volatile var onRunning: (() -> Unit)? = null

    /** Told when the cluster picture starts or stops showing on the tile. */
    @Volatile var listener: ((showing: Boolean) -> Unit)? = null

    /** The stream is running this session: the tile should show it rather than the main screen. */
    val active: Boolean get() = running

    /** The stream has run this session: stopped, it is coming back (a decoder restart). */
    @Volatile var ranThisSession = false
        private set

    /**
     * The layout the cluster display was declared with, set at each service discovery. A new
     * session never keeps the previous one's decoder: a late frame of the old session can start one
     * after the session's end, and it would go on copying the old size's area out of the new frames
     * (a 587x411 area of 800x480 taken from a 1280x720 frame, seen on 2026-11-29).
     */
    fun declared(layout: ClusterGeometry.Layout) = synchronized(lock) {
        stopLocked()
        ranThisSession = false
        codecConfig = null
        width = layout.codecWidth
        height = layout.codecHeight
        this.layout = layout
    }

    /** The layout the running copy was made for: what is really drawn. */
    private var copyLayout: ClusterGeometry.Layout? = null

    /** The size of the picture on the tile: the running copy's, else the one declared; or null. */
    val picture: Pair<Int, Int>? get() = synchronized(lock) { (copyLayout ?: layout)?.let { it.contentWidth to it.contentHeight } }

    /**
     * Lends the tile's surface, or takes it back with null. Returns at once, without waiting for
     * the phone: true when a picture is already decoded and goes on the surface right away. Taking
     * it back is synchronous: once this returns, nothing draws on the old surface.
     */
    fun setTile(surface: Surface?): Boolean = synchronized(lock) {
        if (surface === tile) return@synchronized surface != null && blit?.hasFrame == true
        val had = tile != null
        tile = surface
        val copy = blit
        if (surface == null) {
            copy?.clearOutput()
            if (had) listener?.invoke(false)
            false
        } else {
            copy?.setOutput(surface) == true
        }
    }

    /** One message of the cluster channel carrying video (codec config, frame or fragment). */
    fun process(message: AapMessage) {
        val buf = message.data
        val len = message.size
        val decision = assembler.onMessage(
            message.flags.toInt(),
            startsAt(buf, VideoFragmentAssembler.OFFSET_TIMESTAMP_INDICATION, len),
            startsAt(buf, VideoFragmentAssembler.OFFSET_MEDIA_INDICATION, len),
        )
        when (val action = decision.action) {
            is VideoFragmentAssembler.Action.DecodeWhole -> {
                frame.clear()
                decode(buf, action.payloadOffset, len - action.payloadOffset,
                    action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION)
            }
            is VideoFragmentAssembler.Action.BeginAssembly -> {
                frame.clear()
                assemblingConfig = action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION
                put(buf, action.payloadOffset, len - action.payloadOffset)
            }
            VideoFragmentAssembler.Action.Append -> put(buf, 0, len)
            VideoFragmentAssembler.Action.AppendAndDecode -> {
                if (put(buf, 0, len)) decode(frame.array(), 0, frame.position(), assemblingConfig)
                frame.clear()
            }
            is VideoFragmentAssembler.Action.Discard -> Unit
        }
    }

    private fun put(buf: ByteArray, offset: Int, length: Int): Boolean {
        if (length < 0 || frame.remaining() < length) {
            frame.clear()
            assembler.onOverflow()
            return false
        }
        frame.put(buf, offset, length)
        return true
    }

    private fun decode(buf: ByteArray, offset: Int, length: Int, config: Boolean) = synchronized(lock) {
        if (length <= 0) return@synchronized
        if (config) codecConfig = buf.copyOfRange(offset, offset + length)
        val current = codec ?: start() ?: return@synchronized
        try {
            queue(current, buf, offset, length, config)
        } catch (e: Exception) {
            val detail = (e as? MediaCodec.CodecException)?.diagnosticInfo ?: e.message
            failures++
            useSoftware = true
            retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            AppLog.w("ClusterVideo: decode failed (${e.javaClass.simpleName}: $detail), failure $failures, " +
                "next try with the software decoder")
            stopLocked()
        }
    }

    private fun queue(current: MediaCodec, buf: ByteArray, offset: Int, length: Int, config: Boolean) {
        val index = current.dequeueInputBuffer(TIMEOUT_US)
        if (index < 0) return
        val input = current.getInputBuffer(index) ?: return
        input.clear()
        val size = length.coerceAtMost(input.capacity())
        input.put(buf, offset, size)
        current.queueInputBuffer(index, 0, size, System.nanoTime() / 1000,
            if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
    }

    /** Under the lock: a decoder for the declared size, rendering into the copy's texture. */
    private fun start(): MediaCodec? {
        if (width <= 0 || height <= 0) return null
        if (failures >= MAX_FAILURES) return null
        if (android.os.SystemClock.elapsedRealtime() < retryAfterMs) return null
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            created = if (useSoftware) MediaCodec.createByCodecName(SOFTWARE_AVC)
                else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.configure(format, output(), null, 0)
            created.start()
            codec = created
            running = true
            ranThisSession = true
            outputThread = Thread({ drain(created) }, "cluster-video").apply { start() }
            AppLog.i("ClusterVideo: decoder ${created.name} started ${width}x$height (#77)")
            // The configuration first, or the decoder fails on the first frame.
            codecConfig?.let { runCatching { queue(created, it, 0, it.size, true) } }
            // A tile kept from before this decoder: it gets the picture as soon as there is one.
            tile?.let { blit?.setOutput(it) }
            Thread { onRunning?.invoke() }.start()
            created
        } catch (e: Exception) {
            runCatching { created?.release() }
            releaseOutput()
            failures++
            retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            useSoftware = !useSoftware
            AppLog.w("ClusterVideo: could not start a decoder (${e.javaClass.simpleName}: ${e.message}), " +
                "failure $failures" + if (failures >= MAX_FAILURES) ", giving up for this session" else "")
            null
        }
    }

    /**
     * The map's mask for a picture [contentWidth] pixels wide, as its corner radius and the width of
     * its edge fade: rounded on the cluster, as its other displays are, and faded out over [fadePx]
     * (in the 260 px map's pixels) into the cluster's own background; an app's tile has its own frame
     * and gets neither (#86).
     */
    internal fun mask(contentWidth: Int, onCluster: Boolean, fadePx: Int, cornerPx: Int = CLUSTER_CORNER.toInt()): Pair<Float, Float> {
        if (!onCluster) return 0f to 0f
        val scale = contentWidth / 260f
        return cornerPx.coerceAtLeast(0) * scale to fadePx.coerceAtLeast(0) * scale
    }

    /** Under the lock: the surface a new decoder renders into, the copy's texture. */
    private fun output(): Surface {
        releaseOutput()
        val l = layout
        if (l != null) {
            val app = com.andrerinas.openheadunit.App.instance
            val settings = app?.let { com.andrerinas.openheadunit.App.provide(it).settings }
            val onCluster = settings?.mapTarget == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER
            val mask = mask(l.contentWidth, onCluster, settings?.clusterFadePx ?: 0,
                settings?.clusterCornerPx ?: CLUSTER_CORNER.toInt())
            val created = ClusterBlit(l.codecWidth, l.codecHeight, l.left, l.top, l.contentWidth, l.contentHeight,
                onShown = {
                    ClusterLog.i("picture on the tile: ${l.contentWidth}x${l.contentHeight} from ${l.left},${l.top} " +
                        "of ${l.codecWidth}x${l.codecHeight}")
                    listener?.invoke(true)
                },
                // The battery at arrival over the map, on the cluster and in a tile alike (#86).
                label = { app?.let { com.andrerinas.openheadunit.hud.ArrivalBattery.label(it) } },
                labelScale = com.andrerinas.openheadunit.hud.ArrivalBattery.scale(ClusterSinkProbe.declaredDensity),
                cornerRadius = mask.first,
                edgeFade = mask.second,
            )
            val input = created.start()
            if (input != null) {
                blit = created
                copyLayout = l
                return input
            }
            created.release()
            AppLog.w("ClusterVideo: could not set up the copy to the tile, decoding into nothing")
        }
        val texture = SurfaceTexture(0)
        texture.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
        idleTexture = texture
        return Surface(texture).also { idleSurface = it }
    }

    /** A fresh output for each decoder: one a released codec was connected to is refused (-19). */
    private fun releaseOutput() {
        blit?.release()
        blit = null
        copyLayout = null
        runCatching { idleSurface?.release() }
        runCatching { idleTexture?.release() }
        idleSurface = null
        idleTexture = null
    }

    private fun drain(owner: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running && codec === owner) {
            val index = try { owner.dequeueOutputBuffer(info, TIMEOUT_US) } catch (e: Exception) { break }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = runCatching { owner.outputFormat }.getOrNull()
                ClusterLog.i("decoder output ${format?.getInteger(MediaFormat.KEY_WIDTH)}x${format?.getInteger(MediaFormat.KEY_HEIGHT)}")
                continue
            }
            if (index < 0) continue
            // Rendered into the copy's texture: the copy draws it on the tile and tells when it shows.
            runCatching { owner.releaseOutputBuffer(index, true) }
        }
    }

    /**
     * Test, from adb ([com.andrerinas.openheadunit.app.AdbVideoTestReceiver]): the last decoded
     * frame, whole, saved as a PNG in the app's external files (cluster/frame-N.png), to see what
     * the phone drew and where in the codec frame.
     */
    fun grab(context: android.content.Context) = synchronized(lock) {
        val copy = blit
        val dir = context.getExternalFilesDir("cluster")
        if (copy == null || dir == null) {
            ClusterLog.i("grab: no cluster stream")
            return@synchronized
        }
        val file = java.io.File(dir, "frame-${System.currentTimeMillis()}.png")
        val w = width
        val h = height
        copy.grab(file) { ok -> ClusterLog.i("grab: ${if (ok) "saved ${file.absolutePath}" else "failed"} (${w}x$h)") }
    }

    private const val RETRY_MS = 2_000L
    private const val MAX_FAILURES = 5
    private const val SOFTWARE_AVC = "OMX.google.h264.decoder"

    /** The session ended: the decoder goes, the tile is kept for the next session. */
    fun stop() = synchronized(lock) {
        stopLocked()
        ranThisSession = false
        failures = 0
        retryAfterMs = 0L
        useSoftware = false
        codecConfig = null
    }

    private fun stopLocked() {
        val current = codec
        if (current == null) {
            releaseOutput()
            return
        }
        running = false
        codec = null
        assembler.reset()
        frame.clear()
        runCatching { outputThread?.join(200) }
        outputThread = null
        runCatching { current.stop() }
        runCatching { current.release() }
        // The last picture stays on the tile's surface; the next decoder gets its own copy.
        releaseOutput()
        listener?.invoke(false)
        AppLog.i("ClusterVideo: decoder stopped")
    }

    private fun startsAt(buf: ByteArray, offset: Int, len: Int): Boolean {
        if (len < offset + 4) return false
        val three = buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() && buf[offset + 2] == 1.toByte()
        val four = len >= offset + 5 && buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() &&
            buf[offset + 2] == 0.toByte() && buf[offset + 3] == 1.toByte()
        return three || four
    }
}
