package com.andrerinas.openheadunit.aap.protocol.messages

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class VersionRequestTest {
    @Test fun `the default request asks for 7_0`() {
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 7, 0, 0), Messages.versionRequest)
        assertArrayEquals(Messages.versionRequest, Messages.versionRequest(null))
    }

    @Test fun `a test version is asked for as major and minor`() {
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 7, 0, 0), Messages.versionRequest("7.0"))
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 5, 0, 1), Messages.versionRequest(" 5.1 "))
    }

    @Test fun `a version that cannot be read falls back to the default`() {
        for (bad in listOf("", "7", "7.0.1", "a.b", "0.5", "300.1", "-1.2", "7.256")) {
            assertNull(bad, Messages.parseVersion(bad))
            assertArrayEquals(bad, Messages.versionRequest, Messages.versionRequest(bad))
        }
        assertEquals(7 to 0, Messages.parseVersion("7.0"))
    }

    @Test fun `a phone that refuses the default version is asked the old one next time`() {
        val accepted = byteArrayOf(0, 3, 0, 8, 0, 2, 0, 7, 0, 0, 0, 0)
        val refused = byteArrayOf(0, 3, 0, 8, 0, 2, 0, 1, 0, 7, 0xFF.toByte(), 0xFF.toByte())
        assertEquals(0, Messages.versionResponseStatus(accepted, accepted.size))
        assertEquals(0xFFFF, Messages.versionResponseStatus(refused, refused.size))
        assertNull(Messages.versionResponseStatus(refused, 8))
        assertFalse(Messages.shouldFallBack("7.0", 0, received = true, peerSentBytes = true))
        assertTrue(Messages.shouldFallBack("7.0", 0xFFFF, received = true, peerSentBytes = true))
        assertTrue(Messages.shouldFallBack("7.0", null, received = false, peerSentBytes = true))
        // A silent or broken link says nothing about the version: no fallback.
        assertFalse(Messages.shouldFallBack("7.0", null, received = false, peerSentBytes = false))
        // Stale encrypted bytes (e.g. 0x1703 from a prior session) must NOT trigger fallback to 1.7.
        assertFalse(Messages.shouldFallBack("7.0", null, received = false, peerSentBytes = true, staleSessionData = true))
        // An explicit refusal still falls back even if stale bytes were drained beforehand.
        assertTrue(Messages.shouldFallBack("7.0", 0xFFFF, received = true, peerSentBytes = true, staleSessionData = true))
        // Already the old version: nothing older to fall back to.
        assertFalse(Messages.shouldFallBack("1.7", 0xFFFF, received = true, peerSentBytes = true))
        try {
            Messages.legacyFallback = true
            assertEquals("1.7", Messages.versionToAsk(null))
            assertEquals("5.1", Messages.versionToAsk("5.1"))
        } finally {
            Messages.legacyFallback = false
        }
        assertEquals("7.0", Messages.versionToAsk(null))
    }
}
