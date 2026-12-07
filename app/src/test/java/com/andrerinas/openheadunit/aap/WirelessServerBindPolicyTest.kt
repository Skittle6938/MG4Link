package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessServerBindPolicyTest {

    @Test
    fun `empty advertised IP keeps the wildcard`() {
        assertNull(WirelessServerBindPolicy.bindHostForAdvertisedIp(null))
        assertNull(WirelessServerBindPolicy.bindHostForAdvertisedIp(""))
        assertNull(WirelessServerBindPolicy.bindHostForAdvertisedIp("   "))
        assertNull(WirelessServerBindPolicy.advertisedHost(null))
    }

    @Test
    fun `a SoftAP IPv4 becomes the bind host`() {
        assertEquals(
            "192.168.43.1",
            WirelessServerBindPolicy.bindHostForAdvertisedIp("192.168.43.1")
        )
        assertEquals(
            "192.168.43.1",
            WirelessServerBindPolicy.advertisedHost(" 192.168.43.1 ")
        )
    }

    @Test
    fun `wildcard listening needs a rebind once SoftAP IP is known`() {
        assertTrue(WirelessServerBindPolicy.needsRebind(null, "192.168.43.1"))
        assertTrue(WirelessServerBindPolicy.needsRebind("", "192.168.43.1"))
    }

    @Test
    fun `already on the SoftAP IP does not rebind`() {
        assertFalse(WirelessServerBindPolicy.needsRebind("192.168.43.1", "192.168.43.1"))
    }

    @Test
    fun `wrong SoftAP IP needs a rebind`() {
        assertTrue(WirelessServerBindPolicy.needsRebind("192.168.42.1", "192.168.43.1"))
    }

    @Test
    fun `no advertised IP never forces a rebind`() {
        assertFalse(WirelessServerBindPolicy.needsRebind(null, null))
        assertFalse(WirelessServerBindPolicy.needsRebind("192.168.43.1", null))
        assertFalse(WirelessServerBindPolicy.needsRebind(null, ""))
    }

    @Test
    fun `the hotspot address is bound only while the hotspot holds it (#98)`() {
        val hotspotOff = setOf("127.0.0.1", "192.168.225.47")
        val hotspotOn = hotspotOff + "192.168.33.1"
        assertFalse(WirelessServerBindPolicy.canBindNow("192.168.33.1", hotspotOff))
        assertTrue(WirelessServerBindPolicy.canBindNow("192.168.33.1", hotspotOn))
        assertTrue(WirelessServerBindPolicy.canBindNow(null, hotspotOff))
        assertTrue(WirelessServerBindPolicy.canBindNow("", emptySet()))
    }
}
