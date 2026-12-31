package com.mg4play.carplay.session

import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame

/** Snapshot of CarPlay Now Playing state decoded from iAP2 `0x5001` (`NowPlayingUpdate`). */
data class Mg4NowPlayingState(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val appName: String = "",
    val durationMs: Long = 0L,
    val elapsedSec: Int = 0,
    val playing: Boolean = false,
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
            runCatching { mediaGroup.optionalString(PARAM_TITLE) }.getOrNull()?.let { title ->
                if (title != next.title) {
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
