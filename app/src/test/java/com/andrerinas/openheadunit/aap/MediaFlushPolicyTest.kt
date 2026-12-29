package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFlushPolicyTest {

    @Test
    fun trackSkipAllowedWhenNeverFlushed() {
        assertTrue(
            MediaFlushPolicy.shouldFlushForTrackSkip(
                triggerAtMs = 1_000L,
                lastFlushAtMs = MediaFlushPolicy.NEVER_FLUSHED,
            )
        )
    }

    @Test
    fun trackSkipSuppressedWhenAnotherFlushRanAfterTrigger() {
        assertFalse(
            MediaFlushPolicy.shouldFlushForTrackSkip(
                triggerAtMs = 1_000L,
                lastFlushAtMs = 1_000L,
            )
        )
        assertFalse(
            MediaFlushPolicy.shouldFlushForTrackSkip(
                triggerAtMs = 1_000L,
                lastFlushAtMs = 1_120L,
            )
        )
    }

    @Test
    fun secondTrackSkipAllowedAfterEarlierFlush() {
        assertTrue(
            MediaFlushPolicy.shouldFlushForTrackSkip(
                triggerAtMs = 1_500L,
                lastFlushAtMs = 1_120L,
            )
        )
    }

    @Test
    fun statusPauseFlushAllowedInitiallyThenRespectsCooldown() {
        assertTrue(
            MediaFlushPolicy.shouldFlushForPlaybackStatusPause(
                nowMs = 1_000L,
                lastFlushAtMs = MediaFlushPolicy.NEVER_FLUSHED,
            )
        )
        assertFalse(
            MediaFlushPolicy.shouldFlushForPlaybackStatusPause(
                nowMs = 1_599L,
                lastFlushAtMs = 1_000L,
            )
        )
        assertTrue(
            MediaFlushPolicy.shouldFlushForPlaybackStatusPause(
                nowMs = 1_600L,
                lastFlushAtMs = 1_000L,
            )
        )
    }
}
