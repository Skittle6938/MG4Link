package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbLinkResetPolicyTest {
    @Test
    fun `the first failure resets the link`() {
        assertTrue(UsbLinkResetPolicy.mayReset(nowMs = 5_000, lastResetMs = 0))
    }

    @Test
    fun `a failure right after a reset does not reset again`() {
        assertFalse(UsbLinkResetPolicy.mayReset(nowMs = 100_000, lastResetMs = 90_000))
    }

    @Test
    fun `a minute later it may`() {
        assertTrue(UsbLinkResetPolicy.mayReset(nowMs = 160_000, lastResetMs = 100_000))
    }

    @Test fun `only a wireless adapter whose link can be reset is left without a bye-bye`() {
        fun skips(adapter: Boolean = true, overUsb: Boolean = true, lastResetMs: Long = 0L) =
            UsbLinkResetPolicy.skipsGoodbye(adapter, overUsb, nowMs = 100_000L, lastResetMs = lastResetMs)
        org.junit.Assert.assertTrue(skips())
        org.junit.Assert.assertFalse("a phone on its cable", skips(adapter = false))
        org.junit.Assert.assertFalse("a wireless session", skips(overUsb = false))
        org.junit.Assert.assertFalse("reset a moment ago", skips(lastResetMs = 70_000L))
        org.junit.Assert.assertTrue("reset long ago", skips(lastResetMs = 30_000L))
    }
}
