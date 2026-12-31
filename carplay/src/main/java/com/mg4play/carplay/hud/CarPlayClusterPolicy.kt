package com.mg4play.carplay.hud

import com.evsuite.hardware.saic.SaicCarAudioSource

/**
 * Pure, JVM-testable visibility, geometry, audio-source, and mask policies for MG4Play's
 * instrument-cluster map (`stream 111`) and media card overlays on MG4 `display 1`.
 */
object CarPlayClusterPolicy {
    /** Vendor CarProperty `IPK_CLUSTER_TAB_BTN_STS`: active page on the instrument cluster. */
    const val TAB_PROPERTY = 0x21407b18
    const val TAB_NAVIGATION = 1
    const val TAB_MEDIA = 2

    /** Maximum age (ms) of a cluster tab reading before it is considered stale. */
    const val TAB_FRESH_MS = 1_000L

    /** Raw gear for Reverse (`1 P, 2 R, 3 N, 4 D` across MG4 SWI firmwares). */
    const val RAW_REVERSE = 2

    /** Maximum square overlay side in cluster pixels (right-of-dials free area). */
    const val MAX_SIDE = 260

    /**
     * Grace window after another audio source takes focus during which an in-flight `PLAYING`
     * status update (without a `false -> true` transition) does not prematurely re-show the card.
     */
    const val OTHER_SOURCE_RESUME_GRACE_MS = 2_000L

    /** CarPlay alt-screen (`stream 111`) codec resolution: exact 2× of `260×260`, multiple of 8. */
    const val CLUSTER_MAP_WIDTH = 520
    const val CLUSTER_MAP_HEIGHT = 520
    const val CLUSTER_MAP_FPS = 30

    /** Corner radius and eased edge-fade width in `260 px` cluster-display pixels. */
    const val CLUSTER_CORNER = 12f
    const val CLUSTER_FADE = 16f

    /** SAIC car audio source codes belonging to Apple CarPlay. */
    const val SRC_CARPLAY = SaicCarAudioSource.SRC_CARPLAY
    const val SRC_CARPLAY_ALT = SaicCarAudioSource.SRC_CARPLAY_NAVI
    const val SRC_CARPLAY_TEL = SaicCarAudioSource.SRC_CARPLAY_PHONE

    private val OWN_MEDIA_PACKAGES = setOf(
        SaicCarAudioSource.PKG_ALLGO_CARPLAY,
        "com.allgo.remoteui.mediabrowserservice",
        "com.allgo.rui",
    )

    /** Whether the cluster map overlay may show on the navigation page. */
    fun mapVisible(
        tab: Int?,
        tabAgeMs: Long,
        gearRaw: Int?,
        screenOn: Boolean,
    ): Boolean = screenOn &&
        tab == TAB_NAVIGATION &&
        tabAgeMs <= TAB_FRESH_MS &&
        gearRaw != RAW_REVERSE

    /** Whether the cluster media card may show on the media page. */
    fun mediaVisible(
        enabled: Boolean,
        hasTrack: Boolean,
        otherSourceActive: Boolean,
        tab: Int?,
        tabAgeMs: Long,
        gearRaw: Int?,
        screenOn: Boolean,
    ): Boolean = enabled &&
        hasTrack &&
        !otherSourceActive &&
        screenOn &&
        tab == TAB_MEDIA &&
        tabAgeMs <= TAB_FRESH_MS &&
        gearRaw != RAW_REVERSE

    /**
     * Whether a SAIC car audio source code belongs to a source other than Apple CarPlay.
     * Unknown/empty (`null` or `<= 0`) and CarPlay's own buses (`50`, `52`, `53`) return `false`;
     * all other sources (radio `1..4`, BT `5`, USB `6`/`7`, Android Auto `70`, etc.) return `true`.
     */
    fun isOtherCarSource(source: Int?): Boolean {
        if (source == null || source <= 0) return false
        if (source == SRC_CARPLAY || source == SRC_CARPLAY_ALT || source == SRC_CARPLAY_TEL) {
            return false
        }
        return true
    }

    /**
     * Whether an active [android.media.session.MediaController] belongs to another playing source.
     * Ignores MG4Play itself, stock AllGo CarPlay, AllGo's RemoteUI media browser bridge, and RUI.
     */
    fun isOtherPlayingSession(
        packageName: String?,
        isPlaying: Boolean,
        ownPackageName: String,
    ): Boolean {
        if (!isPlaying || packageName.isNullOrBlank()) return false
        if (packageName == ownPackageName || packageName in OWN_MEDIA_PACKAGES) return false
        return true
    }

    /** Combined external-source check used while CarPlay media playback is paused. */
    fun otherSourceDetected(
        radioPlaying: Boolean?,
        carSource: Int?,
        otherSessionPlaying: Boolean,
    ): Boolean = radioPlaying == true ||
        isOtherCarSource(carSource) ||
        otherSessionPlaying

    /**
     * Whether an incoming playback status clears [otherSourceActive] and restores the media card.
     * A real `paused -> playing` transition restores immediately; a duplicate `PLAYING` update
     * already in flight right after losing focus waits out [OTHER_SOURCE_RESUME_GRACE_MS].
     */
    fun clearsOtherSource(
        wasPlaying: Boolean,
        isPlaying: Boolean?,
        otherSourceActive: Boolean,
        otherSourceAgeMs: Long,
    ): Boolean = otherSourceActive &&
        isPlaying == true &&
        (!wasPlaying || otherSourceAgeMs >= OTHER_SOURCE_RESUME_GRACE_MS)

    /** `[x, y, side]` of the `260×260` overlay in the MG4 cluster's free area right of the dials. */
    fun bounds(width: Int, height: Int): IntArray {
        val side = maxOf(0, minOf(MAX_SIDE, minOf(width, height)))
        val x = if (width >= 424 + side) (width + 424 - side) / 2 else (width - side) / 2
        val y = if (height >= 32 + side) (height + 32 - side) / 2 else (height - side) / 2
        return intArrayOf(x, y, side)
    }

    /** Interpolated playback position (ms), frozen while paused and clamped to [durationMs]. */
    fun positionMs(
        lastPositionMs: Long,
        receivedAtMs: Long,
        nowMs: Long,
        playing: Boolean,
        durationMs: Long,
    ): Long {
        val moved = if (playing) (nowMs - receivedAtMs).coerceAtLeast(0) else 0
        val position = lastPositionMs + moved
        return if (durationMs > 0) position.coerceIn(0, durationMs) else position.coerceAtLeast(0)
    }

    /** Stream `111` codec resolution (`520×520`, exact 2× of `260×260`, multiple of 8, 30 fps). */
    fun clusterMapResolution(): Pair<Int, Int> = CLUSTER_MAP_WIDTH to CLUSTER_MAP_HEIGHT

    /** Corner radius and edge-fade width scaled from the `260 px` cluster design to [contentWidth]. */
    fun mask(contentWidth: Int, fade: Boolean = true): Pair<Float, Float> {
        val scale = contentWidth.coerceAtLeast(0) / MAX_SIDE.toFloat()
        return CLUSTER_CORNER * scale to if (fade) CLUSTER_FADE * scale else 0f
    }
}
