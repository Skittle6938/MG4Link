package com.mg4play.carplay.session

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame
import java.io.ByteArrayOutputStream

/** Snapshot of CarPlay Now Playing state decoded from iAP2 `0x5001` (`NowPlayingUpdate`). */
data class Mg4NowPlayingState(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val appName: String = "",
    val durationMs: Long = 0L,
    val elapsedSec: Int = 0,
    val playing: Boolean = false,
    val artworkTransferId: Int? = null,
)

/** Outcome of processing one iAP2 frame through [Mg4NowPlayingParser]. */
data class Mg4NowPlayingDelta(
    val metadataChanged: Boolean,
    val playbackChanged: Boolean,
    val state: Mg4NowPlayingState,
)

/**
 * Stateful parser for iAP2 `NowPlayingUpdate` (`0x5001`), which iOS sends incrementally (only
 * changed attributes are present in each frame). Feeds both `AllgoCarPlayMediaBridge` (MG4 launcher
 * & `MG4Dash` media card) and `CarPlayRuiBridge.setPlaybackActive`.
 */
class Mg4NowPlayingParser {

    @Volatile
    var current: Mg4NowPlayingState = Mg4NowPlayingState()
        private set

    @Synchronized
    fun accept(frame: Iap2Frame): Mg4NowPlayingDelta? {
        if (frame.messageId != NOW_PLAYING_UPDATE) return null
        val reader = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return null

        var next = current
        var metadataChanged = false
        var playbackChanged = false

        val mediaGroup = runCatching { reader.optionalGroup(GROUP_MEDIA_ITEM) }.getOrNull()
        if (mediaGroup != null) {
            var trackTitleChanged = false
            runCatching { mediaGroup.optionalString(PARAM_TITLE) }.getOrNull()?.let { title ->
                if (title != next.title) {
                    if (next.title.isNotEmpty()) trackTitleChanged = true
                    next = next.copy(title = title)
                    metadataChanged = true
                }
            }
            runCatching { mediaGroup.optionalU32(PARAM_DURATION_MS) }.getOrNull()?.let { durationMs ->
                if (durationMs != next.durationMs) {
                    next = next.copy(durationMs = durationMs)
                    metadataChanged = true
                }
            }
            runCatching { mediaGroup.optionalString(PARAM_ALBUM) }.getOrNull()?.let { album ->
                if (album != next.album) {
                    next = next.copy(album = album)
                    metadataChanged = true
                }
            }
            runCatching { mediaGroup.optionalString(PARAM_ARTIST) }.getOrNull()?.let { artist ->
                if (artist != next.artist) {
                    next = next.copy(artist = artist)
                    metadataChanged = true
                }
            }
            val artworkTransferId = runCatching {
                mediaGroup.optionalU8(PARAM_ARTWORK_TRANSFER_ID)
            }.getOrNull()
            if (artworkTransferId != null) {
                next = next.copy(artworkTransferId = artworkTransferId)
                metadataChanged = true
            } else if (trackTitleChanged && next.artworkTransferId != null) {
                next = next.copy(artworkTransferId = null)
                metadataChanged = true
            }
        }

        val playbackGroup = runCatching { reader.optionalGroup(GROUP_PLAYBACK) }.getOrNull()
        if (playbackGroup != null) {
            runCatching { playbackGroup.optionalU8(PARAM_PLAYBACK_STATUS) }.getOrNull()?.let { status ->
                val isPlaying = status == STATUS_PLAYING
                if (isPlaying != next.playing) {
                    next = next.copy(playing = isPlaying)
                    playbackChanged = true
                }
            }
            runCatching { playbackGroup.optionalU32(PARAM_ELAPSED_MS) }.getOrNull()?.let { elapsedMs ->
                val elapsedSec = (elapsedMs / 1_000L).toInt().coerceAtLeast(0)
                if (elapsedSec != next.elapsedSec) {
                    next = next.copy(elapsedSec = elapsedSec)
                    playbackChanged = true
                }
            }
            runCatching { playbackGroup.optionalString(PARAM_APP_NAME) }.getOrNull()?.let { appName ->
                if (appName != next.appName) {
                    next = next.copy(appName = appName)
                    metadataChanged = true
                }
            }
        }

        if (!metadataChanged && !playbackChanged) return null
        current = next
        return Mg4NowPlayingDelta(metadataChanged, playbackChanged, next)
    }

    @Synchronized
    fun reset(): Mg4NowPlayingState {
        val cleared = Mg4NowPlayingState()
        current = cleared
        return cleared
    }

    companion object {
        const val NOW_PLAYING_UPDATE = 0x5001
        const val PARAM_ARTWORK_TRANSFER_ID = 26

        private const val GROUP_MEDIA_ITEM = 0
        private const val PARAM_TITLE = 1
        private const val PARAM_DURATION_MS = 4
        private const val PARAM_ALBUM = 6
        private const val PARAM_ARTIST = 12

        private const val GROUP_PLAYBACK = 1
        private const val PARAM_PLAYBACK_STATUS = 0
        private const val PARAM_ELAPSED_MS = 1
        private const val PARAM_APP_NAME = 7
        private const val STATUS_PLAYING = 1
    }
}

/**
 * Thread-safe bounded LRU cache mapping iAP2 File Transfer IDs (`0..255`) to received album
 * artwork bytes so out-of-order arrivals (file transfer completing before or after `0x5001`
 * `NowPlayingUpdate`) both resolve immediately.
 */
class Mg4ArtworkStore(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val entries = LinkedHashMap<Int, ByteArray>(maxEntries + 1, 0.75f, true)

    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    @Synchronized
    fun put(transferId: Int, bytes: ByteArray) {
        if (bytes.isEmpty()) {
            entries.remove(transferId)
            return
        }
        entries[transferId] = bytes.copyOf()
        while (entries.size > maxEntries) {
            val eldestKey = entries.entries.iterator().next().key
            entries.remove(eldestKey)
        }
    }

    @Synchronized
    fun get(transferId: Int): ByteArray? = entries[transferId]?.copyOf()

    @Synchronized
    fun remove(transferId: Int) {
        entries.remove(transferId)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_MAX_ENTRIES = 8
        const val MAX_BRIDGE_ARTWORK_BYTES = 200 * 1024
        const val MAX_BRIDGE_ARTWORK_PX = 512
        private const val JPEG_QUALITY_PRIMARY = 85
        private const val JPEG_QUALITY_FALLBACK = 65

        /**
         * Ensures raw artwork bytes fit within [maxBytes] (e.g. `AllgoCarPlayMediaBridge`'s
         * 200 KiB Binder limit). Payloads already `<= maxBytes` are returned unchanged without
         * touching [BitmapFactory]; larger payloads are subsampled to [maxSidePx] and recompressed
         * to JPEG, returning an empty array if decoding fails or the result still exceeds [maxBytes].
         */
        fun compressToJpegIfNeeded(
            rawBytes: ByteArray,
            maxBytes: Int = MAX_BRIDGE_ARTWORK_BYTES,
            maxSidePx: Int = MAX_BRIDGE_ARTWORK_PX,
        ): ByteArray {
            if (rawBytes.isEmpty()) return ByteArray(0)
            if (rawBytes.size <= maxBytes) return rawBytes.copyOf()
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching ByteArray(0)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSidePx) {
                    sample *= 2
                }
                val decoded = BitmapFactory.decodeByteArray(
                    rawBytes,
                    0,
                    rawBytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@runCatching ByteArray(0)
                var scaled: Bitmap? = null
                try {
                    scaled = scaleDownIfNeeded(decoded, maxSidePx)
                    encodeJpegCapped(scaled, maxBytes, JPEG_QUALITY_PRIMARY)
                        ?: encodeJpegCapped(scaled, maxBytes, JPEG_QUALITY_FALLBACK)
                        ?: ByteArray(0)
                } finally {
                    if (scaled != null && scaled !== decoded) scaled.recycle()
                    decoded.recycle()
                }
            }.getOrDefault(ByteArray(0))
        }

        private fun scaleDownIfNeeded(bitmap: Bitmap, maxSidePx: Int): Bitmap {
            val maxDim = maxOf(bitmap.width, bitmap.height)
            if (maxDim <= maxSidePx || maxDim <= 0) return bitmap
            val scale = maxSidePx.toFloat() / maxDim.toFloat()
            val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, w, h, true)
        }

        private fun encodeJpegCapped(bitmap: Bitmap, maxBytes: Int, quality: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
            val bytes = out.toByteArray()
            return if (bytes.size <= maxBytes) bytes else null
        }
    }
}
