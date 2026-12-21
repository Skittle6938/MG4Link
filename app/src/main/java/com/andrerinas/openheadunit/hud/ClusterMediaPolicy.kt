package com.andrerinas.openheadunit.hud

import com.andrerinas.openheadunit.aap.protocol.proto.Control.AudioFocusNotification.AudioFocusStateType
import com.evsuite.hardware.saic.SaicCarAudioSource

/**
 * When and where the Android Auto track goes in the instrument cluster (#76, #117). Pure, so it can be tested.
 *
 * The cluster is the car's second Android display. Its page is the vendor property
 * IPK_CLUSTER_TAB_BTN_STS (1 navigation, 2 media), as MG4-360-Camera-App reads it for its rear view;
 * the free area it leaves on the right is a square of up to 260 px.
 *
 * Pausing Android Auto keeps the card on screen with a frozen progress bar; it yields only when
 * another audio source takes over or Android Auto disconnects.
 */
internal object ClusterMediaPolicy {
    /** IPK_CLUSTER_TAB_BTN_STS: the page the cluster shows. */
    const val TAB_PROPERTY = 0x21407b18
    const val TAB_MEDIA = 2

    /** A page read longer ago than this is not trusted. */
    const val TAB_FRESH_MS = 1_000L

    /** Raw gear for R (1 P, 2 R, 3 N, 4 D on every SWI firmware). */
    const val RAW_REVERSE = 2

    /** Largest side of the card, cluster pixels. */
    const val MAX_SIDE = 260

    /**
     * Window after another source takes focus during which an in-flight `PLAYING` status packet
     * (with no `false -> true` transition) does not immediately re-show the card.
     */
    const val OTHER_SOURCE_RESUME_GRACE_MS = 2_000L

    private val OWN_MEDIA_PACKAGES = setOf(
        SaicCarAudioSource.PKG_ALLGO_ANDROID_AUTO,
        "com.allgo.remoteui.mediabrowserservice",
        "com.allgo.rui",
    )

    private const val PKG_BLUETOOTH = "com.android.bluetooth"

    fun visible(
        enabled: Boolean,
        hasTrack: Boolean,
        otherSourceActive: Boolean,
        tab: Int?,
        tabAgeMs: Long,
        gearRaw: Int?,
        screenOn: Boolean,
    ): Boolean = enabled && hasTrack && !otherSourceActive && screenOn &&
        tab == TAB_MEDIA && tabAgeMs <= TAB_FRESH_MS && gearRaw != RAW_REVERSE

    /**
     * Only a confirmed permanent audio focus loss hands the media page to another source.
     * Transient losses (calls, guidance prompts, ducking) keep the card up without flickering.
     */
    fun isOtherSourceFocusState(state: AudioFocusStateType): Boolean =
        state == AudioFocusStateType.STATE_LOSS

    /**
     * Whether a car media source code belongs to a source other than Android Auto.
     * Unknown/empty (`null` or `<= 0`) never counts as another source. In hybrid Bluetooth mode,
     * Android Auto's own audio rides the car's Bluetooth source (5), so BT is not treated as other.
     */
    fun isOtherCarSource(source: Int?, musicViaBluetooth: Boolean): Boolean {
        if (source == null || source <= 0) return false
        if (source == SaicCarAudioSource.SRC_ANDROID_AUTO) return false
        if (musicViaBluetooth && source == SaicCarAudioSource.SRC_BT) return false
        return true
    }

    /**
     * Whether an active [android.media.session.MediaController] belongs to another playing source.
     * Ignores MG4Link itself, AllGo's RemoteUIMediaBrowserService bridge, and — in hybrid
     * Bluetooth mode — the car's Bluetooth A2DP sink (`com.android.bluetooth`).
     */
    fun isOtherPlayingSession(
        packageName: String?,
        isPlaying: Boolean,
        ownPackageName: String,
        musicViaBluetooth: Boolean,
    ): Boolean {
        if (!isPlaying || packageName.isNullOrBlank()) return false
        if (packageName == ownPackageName || packageName in OWN_MEDIA_PACKAGES) return false
        if (musicViaBluetooth && packageName == PKG_BLUETOOTH) return false
        return true
    }

    /** Combined external-source check used while Android Auto is paused. */
    fun otherSourceDetected(
        radioPlaying: Boolean?,
        carSource: Int?,
        otherSessionPlaying: Boolean,
        musicViaBluetooth: Boolean,
    ): Boolean = radioPlaying == true ||
        isOtherCarSource(carSource, musicViaBluetooth) ||
        otherSessionPlaying

    /**
     * Whether an incoming AA playback status clears [otherSourceActive] and restores the card.
     * A real `paused -> playing` transition restores immediately; a duplicate `PLAYING` tick
     * already in flight right after a focus loss waits out [OTHER_SOURCE_RESUME_GRACE_MS].
     */
    fun clearsOtherSource(
        wasPlaying: Boolean,
        isPlaying: Boolean?,
        otherSourceActive: Boolean,
        otherSourceAgeMs: Long,
    ): Boolean = otherSourceActive && isPlaying == true &&
        (!wasPlaying || otherSourceAgeMs >= OTHER_SOURCE_RESUME_GRACE_MS)

    /** x, y and side of the card on a cluster of [width] × [height], the area right of the dials. */
    fun bounds(width: Int, height: Int): IntArray {
        val side = maxOf(0, minOf(MAX_SIDE, minOf(width, height)))
        val x = if (width >= 424 + side) (width + 424 - side) / 2 else (width - side) / 2
        val y = if (height >= 32 + side) (height + 32 - side) / 2 else (height - side) / 2
        return intArrayOf(x, y, side)
    }

    /** Where playback is now, from the last position the phone sent and when it sent it. */
    fun positionMs(lastPositionMs: Long, receivedAtMs: Long, nowMs: Long, playing: Boolean, durationMs: Long): Long {
        val moved = if (playing) (nowMs - receivedAtMs).coerceAtLeast(0) else 0
        val position = lastPositionMs + moved
        return if (durationMs > 0) position.coerceIn(0, durationMs) else position.coerceAtLeast(0)
    }
}
