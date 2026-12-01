package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.AudioConfigs
import com.andrerinas.openheadunit.aap.protocol.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * #85: the guidance voice is asked at 48 kHz mono, as the car's own Android Auto asks for it, and
 * goes back to 16 kHz when a phone will not take it.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class GuidanceRateTest {

    @After fun reset() {
        GuidanceRate.endSession(0)
        AudioConfigs.guidanceSampleRate = GuidanceRate.STANDARD
    }

    @Test fun `48 kHz by default, 16 kHz when the driver says so`() {
        assertEquals(48_000, GuidanceRate.declared(highQuality = true, refusals = 0))
        assertEquals(16_000, GuidanceRate.declared(highQuality = false, refusals = 0))
    }

    @Test fun `one refused session is not enough, two go back to 16 kHz`() {
        assertEquals(48_000, GuidanceRate.declared(highQuality = true, refusals = 1))
        assertEquals(16_000, GuidanceRate.declared(highQuality = true, refusals = GuidanceRate.LIMIT))
        assertEquals(16_000, GuidanceRate.declared(highQuality = true, refusals = GuidanceRate.LIMIT + 1))
    }

    @Test fun `a 48 kHz session that never opens the guidance channel counts, one that opens it clears`() {
        assertEquals(1, GuidanceRate.next(previous = 0, declaredRate = 48_000, channelOpened = false))
        assertEquals(2, GuidanceRate.next(previous = 1, declaredRate = 48_000, channelOpened = false))
        assertEquals(0, GuidanceRate.next(previous = 1, declaredRate = 48_000, channelOpened = true))
    }

    @Test fun `back at 16 kHz, a session that works keeps 16 kHz`() {
        assertEquals(2, GuidanceRate.next(previous = 2, declaredRate = 16_000, channelOpened = true))
    }

    /** The same early end at 16 kHz shows the rate was not the cause: 48 kHz is tried again. */
    @Test fun `back at 16 kHz, a session that ends the same way clears the refusals`() {
        assertEquals(0, GuidanceRate.next(previous = 2, declaredRate = 16_000, channelOpened = false))
    }

    @Test fun `16 kHz by choice never counts`() {
        assertEquals(0, GuidanceRate.next(previous = 0, declaredRate = 16_000, channelOpened = true))
        assertEquals(0, GuidanceRate.next(previous = 0, declaredRate = 16_000, channelOpened = false))
    }

    @Test fun `a session that announced nothing changes nothing`() {
        assertNull(GuidanceRate.endSession(previous = 1))
    }

    @Test fun `a session the phone drops before the guidance channel is a refusal`() {
        GuidanceRate.onDeclared(GuidanceRate.HIGH)
        assertEquals(1, GuidanceRate.endSession(previous = 0))
        // The session is over: a second end reports nothing.
        assertNull(GuidanceRate.endSession(previous = 1))
    }

    @Test fun `a session where the phone opens the guidance channel clears the refusals`() {
        GuidanceRate.onDeclared(GuidanceRate.HIGH)
        GuidanceRate.onChannelOpened()
        assertEquals(0, GuidanceRate.endSession(previous = 1))
    }

    @Test fun `a channel opened in one session does not count for the next`() {
        GuidanceRate.onDeclared(GuidanceRate.HIGH)
        GuidanceRate.onChannelOpened()
        GuidanceRate.endSession(previous = 0)
        GuidanceRate.onDeclared(GuidanceRate.HIGH)
        assertEquals(1, GuidanceRate.endSession(previous = 0))
    }

    @Test fun `the guidance channel follows the session's rate, mono 16 bits`() {
        AudioConfigs.guidanceSampleRate = GuidanceRate.HIGH
        val high = AudioConfigs.get(Channel.ID_AU1)
        assertEquals(48_000, high.sampleRate)
        assertEquals(1, high.numberOfChannels)
        assertEquals(16, high.numberOfBits)
        AudioConfigs.guidanceSampleRate = GuidanceRate.STANDARD
        assertEquals(16_000, AudioConfigs.get(Channel.ID_AU1).sampleRate)
        assertEquals(1, AudioConfigs.get(Channel.ID_AU1).numberOfChannels)
    }

    /**
     * Voice and system sounds both announced at 48 kHz, the phone no longer connected (2026-10-28);
     * the car's own app announces no system-sound sink.
     */
    @Test fun `system sounds stay at 16 kHz mono and music at 48 kHz stereo, whatever the voice`() {
        for (rate in listOf(GuidanceRate.HIGH, GuidanceRate.STANDARD)) {
            AudioConfigs.guidanceSampleRate = rate
            assertEquals(16_000, AudioConfigs.get(Channel.ID_AU2).sampleRate)
            assertEquals(1, AudioConfigs.get(Channel.ID_AU2).numberOfChannels)
            assertEquals(48_000, AudioConfigs.get(Channel.ID_AUD).sampleRate)
            assertEquals(2, AudioConfigs.get(Channel.ID_AUD).numberOfChannels)
        }
    }
}
