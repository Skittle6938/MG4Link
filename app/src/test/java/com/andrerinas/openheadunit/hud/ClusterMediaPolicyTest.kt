package com.andrerinas.openheadunit.hud

import com.andrerinas.openheadunit.aap.protocol.proto.Control.AudioFocusNotification.AudioFocusStateType
import com.evsuite.hardware.saic.SaicCarAudioSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #76, #117: when and where the Android Auto track goes in the instrument cluster. */
class ClusterMediaPolicyTest {

    private fun visible(
        enabled: Boolean = true,
        track: Boolean = true,
        otherSource: Boolean = false,
        tab: Int? = 2,
        age: Long = 100,
        gear: Int? = 4,
        screen: Boolean = true,
    ) = ClusterMediaPolicy.visible(enabled, track, otherSource, tab, age, gear, screen)

    @Test fun `only on the media page, staying visible in pause until another source or disconnect`() {
        assertTrue(visible())
        assertFalse(visible(enabled = false))
        assertFalse(visible(track = false)) // disconnect / clear
        assertFalse(visible(otherSource = true)) // another source took over
        assertFalse(visible(tab = 1))
        assertFalse(visible(tab = null))
        assertFalse(visible(age = 2_000))
    }

    @Test fun `never in reverse or with the screen off`() {
        assertFalse(visible(gear = 2))
        assertTrue(visible(gear = null))
        assertFalse(visible(screen = false))
    }

    @Test fun `the free area right of the dials`() {
        assertArrayEquals(intArrayOf(482, 126, 260), ClusterMediaPolicy.bounds(800, 480))
        assertEquals(0, ClusterMediaPolicy.bounds(0, 0)[2])
    }

    @Test fun `progress moves on between the phone's updates, and stops when paused`() {
        assertEquals(12_500, ClusterMediaPolicy.positionMs(10_000, 1_000, 3_500, playing = true, durationMs = 200_000))
        assertEquals(10_000, ClusterMediaPolicy.positionMs(10_000, 1_000, 3_500, playing = false, durationMs = 200_000))
        assertEquals(200_000, ClusterMediaPolicy.positionMs(199_000, 0, 5_000, playing = true, durationMs = 200_000))
    }

    @Test fun `only permanent audio focus loss yields the card, never transient calls or guidance`() {
        assertTrue(ClusterMediaPolicy.isOtherSourceFocusState(AudioFocusStateType.STATE_LOSS))
        assertFalse(ClusterMediaPolicy.isOtherSourceFocusState(AudioFocusStateType.STATE_LOSS_TRANSIENT))
        assertFalse(ClusterMediaPolicy.isOtherSourceFocusState(AudioFocusStateType.STATE_LOSS_TRANSIENT_CAN_DUCK))
        assertFalse(ClusterMediaPolicy.isOtherSourceFocusState(AudioFocusStateType.STATE_GAIN))
        assertFalse(ClusterMediaPolicy.isOtherSourceFocusState(AudioFocusStateType.STATE_GAIN_TRANSIENT))
    }

    @Test fun `car source detection ignores AA, unknown values, and Bluetooth in hybrid mode`() {
        // Unknown / empty never causes a false positive.
        assertFalse(ClusterMediaPolicy.isOtherCarSource(null, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherCarSource(0, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherCarSource(-1, musicViaBluetooth = true))

        // Android Auto (70) is always our own source.
        assertFalse(ClusterMediaPolicy.isOtherCarSource(SaicCarAudioSource.SRC_ANDROID_AUTO, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherCarSource(SaicCarAudioSource.SRC_ANDROID_AUTO, musicViaBluetooth = true))

        // Bluetooth (5): own path in hybrid BT mode, other source in Wi-Fi audio mode.
        assertFalse(ClusterMediaPolicy.isOtherCarSource(SaicCarAudioSource.SRC_BT, musicViaBluetooth = true))
        assertTrue(ClusterMediaPolicy.isOtherCarSource(SaicCarAudioSource.SRC_BT, musicViaBluetooth = false))

        // Radio (1..4), USB (6, 7), USB video (18), CarPlay (50) are always other sources.
        for (src in listOf(1, 2, 3, 4, SaicCarAudioSource.SRC_USB1, SaicCarAudioSource.SRC_USB2, 18, SaicCarAudioSource.SRC_CARPLAY)) {
            assertTrue("source $src (Wi-Fi)", ClusterMediaPolicy.isOtherCarSource(src, musicViaBluetooth = false))
            assertTrue("source $src (BT)", ClusterMediaPolicy.isOtherCarSource(src, musicViaBluetooth = true))
        }
    }

    @Test fun `active media session detection ignores MG4Link, AllGo bridge, and BT in hybrid mode`() {
        val own = "com.allgo.app.androidauto"
        // Own packages never trigger.
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession(own, isPlaying = true, ownPackageName = own, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession("com.allgo.app.androidauto.phone", isPlaying = true, ownPackageName = "com.allgo.app.androidauto.phone", musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession("com.allgo.remoteui.mediabrowserservice", isPlaying = true, ownPackageName = own, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession("com.allgo.rui", isPlaying = true, ownPackageName = own, musicViaBluetooth = false))

        // Bluetooth A2DP sink ignored in hybrid BT mode, detected in Wi-Fi audio mode.
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession("com.android.bluetooth", isPlaying = true, ownPackageName = own, musicViaBluetooth = true))
        assertTrue(ClusterMediaPolicy.isOtherPlayingSession("com.android.bluetooth", isPlaying = true, ownPackageName = own, musicViaBluetooth = false))

        // Radio Dash / stock radio / third-party media apps trigger only while actually playing.
        assertTrue(ClusterMediaPolicy.isOtherPlayingSession("com.saicmotor.radio", isPlaying = true, ownPackageName = own, musicViaBluetooth = true))
        assertTrue(ClusterMediaPolicy.isOtherPlayingSession("com.mg4radio.app", isPlaying = true, ownPackageName = own, musicViaBluetooth = true))
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession("com.mg4radio.app", isPlaying = false, ownPackageName = own, musicViaBluetooth = true))
        assertFalse(ClusterMediaPolicy.isOtherPlayingSession(null, isPlaying = true, ownPackageName = own, musicViaBluetooth = false))
    }

    @Test fun `combined external source check covers radio, car source and sessions`() {
        // Paused AA with nothing else playing stays visible.
        assertFalse(ClusterMediaPolicy.otherSourceDetected(radioPlaying = false, carSource = 70, otherSessionPlaying = false, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.otherSourceDetected(radioPlaying = null, carSource = null, otherSessionPlaying = false, musicViaBluetooth = false))
        assertFalse(ClusterMediaPolicy.otherSourceDetected(radioPlaying = false, carSource = 5, otherSessionPlaying = false, musicViaBluetooth = true))

        // Stock radio / Radio Dash tuner playing hides the card.
        assertTrue(ClusterMediaPolicy.otherSourceDetected(radioPlaying = true, carSource = 70, otherSessionPlaying = false, musicViaBluetooth = false))
        assertTrue(ClusterMediaPolicy.otherSourceDetected(radioPlaying = true, carSource = 5, otherSessionPlaying = false, musicViaBluetooth = true))

        // USB or another media session playing hides the card.
        assertTrue(ClusterMediaPolicy.otherSourceDetected(radioPlaying = false, carSource = 7, otherSessionPlaying = false, musicViaBluetooth = true))
        assertTrue(ClusterMediaPolicy.otherSourceDetected(radioPlaying = false, carSource = 5, otherSessionPlaying = true, musicViaBluetooth = true))
    }

    @Test fun `resuming AA restores the card while ignoring an in-flight playing packet after focus loss`() {
        // Immediate restore on a paused -> playing transition.
        assertTrue(ClusterMediaPolicy.clearsOtherSource(wasPlaying = false, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = 100))

        // In-flight PLAYING right after STATE_LOSS (before phone paused) does not prematurely re-show.
        assertFalse(ClusterMediaPolicy.clearsOtherSource(wasPlaying = true, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = 150))

        // If still playing past the grace window, restores.
        assertTrue(ClusterMediaPolicy.clearsOtherSource(wasPlaying = true, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = ClusterMediaPolicy.OTHER_SOURCE_RESUME_GRACE_MS))

        // A paused status never clears otherSourceActive.
        assertFalse(ClusterMediaPolicy.clearsOtherSource(wasPlaying = false, isPlaying = false, otherSourceActive = true, otherSourceAgeMs = 10_000))
        assertFalse(ClusterMediaPolicy.clearsOtherSource(wasPlaying = false, isPlaying = null, otherSourceActive = true, otherSourceAgeMs = 10_000))

        // No-op when otherSourceActive is already false.
        assertFalse(ClusterMediaPolicy.clearsOtherSource(wasPlaying = false, isPlaying = true, otherSourceActive = false, otherSourceAgeMs = 0))
    }
}
