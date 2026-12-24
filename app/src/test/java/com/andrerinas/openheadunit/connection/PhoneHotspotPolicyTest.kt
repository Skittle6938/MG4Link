package com.andrerinas.openheadunit.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHotspotPolicyTest {

    @Test
    fun `ipv4FromLittleEndianInt decodes Android DHCP gateway integers`() {
        // 192.168.43.1 in little-endian: 0x012BA8C0
        assertEquals("192.168.43.1", PhoneHotspotPolicy.ipv4FromLittleEndianInt(0x012BA8C0))
        // 10.0.0.1 in little-endian: 0x0100000A
        assertEquals("10.0.0.1", PhoneHotspotPolicy.ipv4FromLittleEndianInt(0x0100000A))
        assertNull(PhoneHotspotPolicy.ipv4FromLittleEndianInt(0))
        // 0.1.2.3 in little-endian: 0x03020100
        assertNull(PhoneHotspotPolicy.ipv4FromLittleEndianInt(0x03020100))
        // 127.0.0.1 in little-endian: 0x0100007F
        assertNull(PhoneHotspotPolicy.ipv4FromLittleEndianInt(0x0100007F))
    }

    @Test
    fun `isUsableGateway accepts valid IPv4 and rejects empty, zero, loopback or invalid strings`() {
        assertTrue(PhoneHotspotPolicy.isUsableGateway("192.168.43.1"))
        assertTrue(PhoneHotspotPolicy.isUsableGateway(" 172.20.10.1 "))
        assertFalse(PhoneHotspotPolicy.isUsableGateway(null))
        assertFalse(PhoneHotspotPolicy.isUsableGateway(""))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("0.0.0.0"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("0.1.2.3"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("127.0.0.1"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("127.0.0.2"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("256.1.1.1"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("192.168.1.256"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("-1.2.3.4"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("192.168.1.a"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("fe80::1"))
        assertFalse(PhoneHotspotPolicy.isUsableGateway("192.168.1"))
    }

    @Test
    fun `backoffDelayMs progresses and clamps cleanly`() {
        assertEquals(3_000L, PhoneHotspotPolicy.backoffDelayMs(-1))
        assertEquals(3_000L, PhoneHotspotPolicy.backoffDelayMs(0))
        assertEquals(5_000L, PhoneHotspotPolicy.backoffDelayMs(1))
        assertEquals(10_000L, PhoneHotspotPolicy.backoffDelayMs(2))
        assertEquals(15_000L, PhoneHotspotPolicy.backoffDelayMs(3))
        assertEquals(15_000L, PhoneHotspotPolicy.backoffDelayMs(99))
    }

    @Test
    fun `shouldAttemptConnect enforces every safety guard`() {
        assertTrue(
            PhoneHotspotPolicy.shouldAttemptConnect(
                enabled = true,
                isBusy = false,
                isUsbPreempting = false,
                userExited = false,
                inCooldown = false,
                climateHeld = false
            )
        )
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(false, false, false, false, false, false))
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(true, true, false, false, false, false))
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(true, false, true, false, false, false))
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(true, false, false, true, false, false))
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(true, false, false, false, true, false))
        assertFalse(PhoneHotspotPolicy.shouldAttemptConnect(true, false, false, false, false, true))
    }

    @Test
    fun `normalizeSsid trims quotes and rejects blank or unknown placeholders`() {
        assertEquals("MyPhone", PhoneHotspotPolicy.normalizeSsid("\"MyPhone\""))
        assertEquals("MyPhone", PhoneHotspotPolicy.normalizeSsid("  MyPhone  "))
        assertNull(PhoneHotspotPolicy.normalizeSsid(null))
        assertNull(PhoneHotspotPolicy.normalizeSsid(""))
        assertNull(PhoneHotspotPolicy.normalizeSsid("\"\""))
        assertNull(PhoneHotspotPolicy.normalizeSsid("<unknown ssid>"))
        assertNull(PhoneHotspotPolicy.normalizeSsid("\"<unknown ssid>\""))
    }

    @Test
    fun `preferredHotspotNetworkId switches from home Wi-Fi to strongest saved known hotspot`() {
        val saved = listOf(
            PhoneHotspotPolicy.SavedWifiNetwork("\"HomeWifi\"", 1),
            PhoneHotspotPolicy.SavedWifiNetwork("\"PhoneA\"", 2),
            PhoneHotspotPolicy.SavedWifiNetwork("\"PhoneB\"", 3),
            PhoneHotspotPolicy.SavedWifiNetwork("\"Invalid\"", -1),
        )
        val scanned = listOf(
            PhoneHotspotPolicy.ScannedWifiNetwork("HomeWifi", -35),
            PhoneHotspotPolicy.ScannedWifiNetwork("PhoneA", -65),
            PhoneHotspotPolicy.ScannedWifiNetwork("PhoneB", -52),
            PhoneHotspotPolicy.ScannedWifiNetwork("UnsavedKnown", -40),
        )
        // Empty known set -> no switch
        assertNull(PhoneHotspotPolicy.preferredHotspotNetworkId(emptySet(), "HomeWifi", saved, scanned))
        // Already on a known hotspot -> no switch
        assertNull(PhoneHotspotPolicy.preferredHotspotNetworkId(setOf("PhoneA"), "\"PhoneA\"", saved, scanned))
        // On home Wi-Fi (even with stronger signal) -> pick strongest saved known hotspot (PhoneB)
        assertEquals(
            3,
            PhoneHotspotPolicy.preferredHotspotNetworkId(
                knownSsids = setOf("PhoneA", "PhoneB", "UnsavedKnown", "Invalid"),
                currentSsid = "\"HomeWifi\"",
                saved = saved,
                scanned = scanned
            )
        )
        // Unknown current SSID placeholder -> still switch to strongest saved known hotspot
        assertEquals(
            3,
            PhoneHotspotPolicy.preferredHotspotNetworkId(
                knownSsids = setOf("PhoneA", "PhoneB"),
                currentSsid = "<unknown ssid>",
                saved = saved,
                scanned = scanned
            )
        )
    }
}
