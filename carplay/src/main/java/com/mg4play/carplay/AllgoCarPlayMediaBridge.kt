package com.mg4play.carplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Publishes CarPlay Now Playing title, artist, album, cover art, and play state to AllGo's
 * `RemoteUIMediaBrowserService` so the stock MG4 launcher, status bar, and `MG4Dash` media card
 * display CarPlay playback natively.
 *
 * Uses the exact CarPlay bind action (`com.allgo.action.carplayservice`) verified in
 * `AllgoCarplay_EH32.vdex` and `RemoteUIMediaBrowserService_EH32.vdex` across MG4 firmwares.
 */
class AllgoCarPlayMediaBridge(context: Context) {

    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4play-media-card").apply { isDaemon = true }
    }

    @Volatile private var closed = false
    @Volatile private var binder: IBinder? = null
    @Volatile private var bound = false
    @Volatile private var sessionActive = false
    @Volatile private var lastMetadata: Parcelled? = null
    @Volatile private var pendingRawMetadata: PendingRawMetadata? = null
    @Volatile private var lastPlaying: Boolean? = null
    @Volatile private var lastPositionSec = 0

    private class Parcelled(val write: (Parcel) -> Unit)

    private class PendingRawMetadata(
        val title: String,
        val artist: String,
        val album: String,
        val rawArtBytes: ByteArray?,
        val durationMs: Long,
    )

    private fun post(block: () -> Unit) {
        synchronized(stateLock) {
            if (closed || executor.isShutdown) return
            try {
                executor.execute(block)
            } catch (_: RejectedExecutionException) {
                // Closed concurrently.
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            post {
                if (closed || !bound) return@post
                binder = service
                Log.i(TAG, "Connected to RemoteUIMediaBrowserService")
                if (!sessionActive) return@post
                sendSessionStatus(true)
                lastMetadata?.let { send(TX_METADATA, it.write) }
                lastPlaying?.let { sendPlayback(it, lastPositionSec) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            Log.i(TAG, "RemoteUIMediaBrowserService disconnected")
        }
    }

    fun sessionStarted() {
        post {
            if (closed) return@post
            sessionActive = true
            materializePendingRawMetadataOnExecutor()
            if (!bound) {
                bound = try {
                    appContext.bindService(
                        Intent(ACTION_CARPLAY).setComponent(COMPONENT),
                        connection,
                        Context.BIND_AUTO_CREATE,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Bind to RemoteUIMediaBrowserService failed: ${e.message}")
                    false
                }
            }
            sendSessionStatus(true)
            lastMetadata?.let { send(TX_METADATA, it.write) }
            lastPlaying?.let { sendPlayback(it, lastPositionSec) }
        }
    }

    fun sessionEnded() {
        post { endSessionOnExecutor() }
    }

    fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            runCatching { executor.execute { endSessionOnExecutor() } }
            executor.shutdown()
        }
    }

    fun metadata(title: String, artist: String, album: String, art: Bitmap?, durationMs: Long) {
        post {
            if (closed) return@post
            pendingRawMetadata = null
            val artBytes = encodeCappedArtwork(art)
            publishMetadataOnExecutor(title, artist, album, artBytes, durationMs, emit = sessionActive)
        }
    }

    fun metadataWithArtBytes(
        title: String,
        artist: String,
        album: String,
        artBytes: ByteArray,
        durationMs: Long,
    ) {
        val safeArt = if (artBytes.size <= MAX_ARTWORK_BYTES) artBytes.copyOf() else ByteArray(0)
        post {
            if (closed) return@post
            pendingRawMetadata = null
            publishMetadataOnExecutor(title, artist, album, safeArt, durationMs, emit = sessionActive)
        }
    }

    /**
     * Accepts raw artwork bytes (possibly > 200 KiB from iAP2 File Transfer) and performs any
     * needed subsampling/JPEG compression on this bridge's background executor so transport pump
     * threads are never stalled.
     *
     * Updates received before [sessionStarted] (e.g. initial iAP2 `0x5001` + Session 12 artwork
     * arriving before AirPlay `RECORD`) are cached and replayed automatically once the session
     * becomes active.
     */
    fun metadataWithRawArt(
        title: String,
        artist: String,
        album: String,
        rawArtBytes: ByteArray?,
        durationMs: Long,
    ) {
        val rawCopy = rawArtBytes?.takeIf { it.isNotEmpty() }?.copyOf()
        post {
            if (closed) return@post
            if (!sessionActive) {
                lastMetadata = null
                pendingRawMetadata = PendingRawMetadata(title, artist, album, rawCopy, durationMs)
                return@post
            }
            pendingRawMetadata = null
            val compressed = compressRawArtwork(rawCopy)
            publishMetadataOnExecutor(title, artist, album, compressed, durationMs, emit = true)
        }
    }

    fun playback(isPlaying: Boolean, positionSec: Int) {
        post {
            if (closed) return@post
            lastPlaying = isPlaying
            lastPositionSec = positionSec.coerceAtLeast(0)
            if (sessionActive) {
                sendPlayback(isPlaying, lastPositionSec)
            }
        }
    }

    internal fun flushForTests(timeoutMs: Long = 2_000L): Boolean {
        val latch = CountDownLatch(1)
        post { latch.countDown() }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun materializePendingRawMetadataOnExecutor() {
        val pending = pendingRawMetadata ?: return
        pendingRawMetadata = null
        val compressed = compressRawArtwork(pending.rawArtBytes)
        publishMetadataOnExecutor(
            title = pending.title,
            artist = pending.artist,
            album = pending.album,
            artBytes = compressed,
            durationMs = pending.durationMs,
            emit = false,
        )
    }

    private fun compressRawArtwork(rawCopy: ByteArray?): ByteArray =
        if (rawCopy != null) {
            com.mg4play.carplay.session.Mg4ArtworkStore.compressToJpegIfNeeded(
                rawBytes = rawCopy,
                maxBytes = MAX_ARTWORK_BYTES,
            )
        } else {
            ByteArray(0)
        }

    private fun endSessionOnExecutor() {
        val wasActiveOrBound = sessionActive || bound
        sessionActive = false
        pendingRawMetadata = null
        lastMetadata = null
        lastPlaying = null
        lastPositionSec = 0
        if (!wasActiveOrBound) return
        sendSessionStatus(false)
        if (bound) {
            runCatching { appContext.unbindService(connection) }
            bound = false
            binder = null
        }
    }

    private fun publishMetadataOnExecutor(
        title: String,
        artist: String,
        album: String,
        artBytes: ByteArray,
        durationMs: Long,
        emit: Boolean,
    ) {
        val write: (Parcel) -> Unit = { p ->
            writeMetadataParcel(p, title, artist, album, artBytes, durationMs)
        }
        lastMetadata = Parcelled(write)
        if (emit) {
            send(TX_METADATA, write)
        }
    }

    private fun encodeCappedArtwork(art: Bitmap?): ByteArray {
        val bitmap = art?.takeIf { !it.isRecycled } ?: return ByteArray(0)
        return runCatching {
            val scaled = downscaleIfNeeded(bitmap)
            try {
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, ART_JPEG_QUALITY, out)
                    val bytes = out.toByteArray()
                    if (bytes.size <= MAX_ARTWORK_BYTES) bytes else ByteArray(0)
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun downscaleIfNeeded(bitmap: Bitmap): Bitmap {
        val maxDim = maxOf(bitmap.width, bitmap.height)
        if (maxDim <= MAX_ARTWORK_PX || maxDim <= 0) return bitmap
        val scale = MAX_ARTWORK_PX.toFloat() / maxDim.toFloat()
        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun sendPlayback(isPlaying: Boolean, positionSec: Int) {
        send(TX_PLAYBACK) { p ->
            writePlaybackParcel(p, isPlaying, positionSec)
        }
    }

    private fun sendSessionStatus(active: Boolean) {
        val remote = binder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(if (active) 1 else 0)
            remote.transact(TX_SESSION_STATUS, data, reply, 0)
            reply.readException()
        } catch (e: Exception) {
            Log.w(TAG, "sendSessionStatus($active) failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun send(code: Int, body: (Parcel) -> Unit) {
        val remote = binder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(1)
            body(data)
            remote.transact(code, data, reply, 0)
            reply.readException()
        } catch (e: Exception) {
            Log.w(TAG, "RemoteUIMediaBrowserService tx $code failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    companion object {
        private const val TAG = "MG4PlayMediaCard"
        val COMPONENT = ComponentName(
            "com.allgo.remoteui.mediabrowserservice",
            "com.allgo.remoteui.mediabrowserservice.RemoteUIMediaBrowserService",
        )
        const val ACTION_CARPLAY = "com.allgo.action.carplayservice"
        const val DESCRIPTOR =
            "com.allgo.remoteui.mediabrowserservice.RemoteUIMediaBrowserServiceInterface"
        const val TX_METADATA = 1
        const val TX_PLAYBACK = 2
        const val TX_SESSION_STATUS = 3
        const val STATE_PLAYING = 2
        const val STATE_PAUSED = 3
        const val MAX_ARTWORK_BYTES = 200 * 1024
        private const val MAX_ARTWORK_PX = 512
        private const val ART_JPEG_QUALITY = 85

        /** RemoteUIMediaPlaybackMetadata: song, album, artist, artLen, artLen, art, playlist, durationMs, rating. */
        internal fun writeMetadataParcel(
            p: Parcel,
            title: String,
            artist: String,
            album: String,
            artBytes: ByteArray,
            durationMs: Long,
        ) {
            p.writeString(title)
            p.writeString(album)
            p.writeString(artist)
            p.writeInt(artBytes.size)
            p.writeInt(artBytes.size)
            p.writeByteArray(artBytes)
            p.writeString(album)
            p.writeInt(durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
            p.writeInt(0)
        }

        /** RemoteUIMediaPlaybackInfo: state (2 playing, 3 paused), mediaSource, playbackSeconds, shuffle, repeat, repeatOne, elapsedAvailable. */
        internal fun writePlaybackParcel(p: Parcel, isPlaying: Boolean, positionSec: Int) {
            p.writeInt(if (isPlaying) STATE_PLAYING else STATE_PAUSED)
            p.writeString(null)
            p.writeInt(positionSec.coerceAtLeast(0))
            p.writeInt(0)
            p.writeInt(0)
            p.writeInt(0)
            p.writeInt(1)
        }
    }
}
