package com.mg4play.carplay.protocol.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayBonjourTest {

    @Test
    fun mdnsHostName_includesSanitizedInterfaceNameToPreventRfc6762Collision() {
        assertEquals(
            "carplay-C4BB4C34D5DB-ap0",
            CarPlayBonjourProtocol.mdnsHostName("C4:BB:4C:34:D5:DB", "ap0"),
        )
        assertEquals(
            "carplay-C4BB4C34D5DB-usb0",
            CarPlayBonjourProtocol.mdnsHostName("C4:BB:4C:34:D5:DB", "usb0"),
        )
        assertEquals(
            "carplay-C4BB4C34D5DB",
            CarPlayBonjourProtocol.mdnsHostName("C4:BB:4C:34:D5:DB", null),
        )
        assertEquals(
            "carplay-C4BB4C34D5DB",
            CarPlayBonjourProtocol.mdnsHostName("C4:BB:4C:34:D5:DB", "   "),
        )
    }

    @Test
    fun selectMatchingAddress_discardsCrossInterfaceIpv6AndSubnetMismatchedIpv4() {
        val localAp0 = InetAddress.getByName("192.168.43.1") as Inet4Address
        val leakedUsb0V6 = InetAddress.getByName("fe80::1234:5678:9abc:def0") as Inet6Address
        val leakedWlan0V4 = InetAddress.getByName("192.168.1.42") as Inet4Address
        val phoneOnAp0V4 = InetAddress.getByName("192.168.43.88") as Inet4Address

        // Cross-interface USB IPv6 leakage on ap0/wlan0 must be discarded.
        assertNull(
            CarPlayBonjourProtocol.selectMatchingAddress(
                candidates = listOf(leakedUsb0V6),
                localAddress = localAp0,
                localPrefixLength = 24,
                localIfaceName = "ap0",
            ),
        )

        // Cross-interface wlan0 IPv4 leakage on ap0 (/24) must be discarded.
        assertNull(
            CarPlayBonjourProtocol.selectMatchingAddress(
                candidates = listOf(leakedWlan0V4, localAp0),
                localAddress = localAp0,
                localPrefixLength = 24,
                localIfaceName = "ap0",
            ),
        )

        // Matching ap0 /24 peer is selected even when leaked addresses precede it.
        val chosen = CarPlayBonjourProtocol.selectMatchingAddress(
            candidates = listOf(leakedUsb0V6, leakedWlan0V4, localAp0, phoneOnAp0V4),
            localAddress = localAp0,
            localPrefixLength = 24,
            localIfaceName = "ap0",
        )
        assertEquals("192.168.43.88", chosen?.hostAddress)
    }

    @Test
    fun selectMatchingAddress_filtersIpv6ByLinkLocalAndScopeId() {
        val localUsb0Bytes = InetAddress.getByName("fe80::1").address
        val localUsb0 = Inet6Address.getByAddress(null, localUsb0Bytes, 7)

        val peerAp0Scoped = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::2").address, 5)
        val globalV6 = InetAddress.getByName("2001:db8::42") as Inet6Address
        val ipv4 = InetAddress.getByName("192.168.43.88") as Inet4Address
        val unscopedPeerV6 = InetAddress.getByName("fe80::3") as Inet6Address

        // Reject IPv4, global IPv6, self, and wrong-interface scopeId (ap0=5 != usb0=7).
        assertNull(
            CarPlayBonjourProtocol.selectMatchingAddress(
                candidates = listOf(ipv4, globalV6, localUsb0, peerAp0Scoped),
                localAddress = localUsb0,
                localIfaceName = "usb0",
            ),
        )

        // Unscoped link-local IPv6 is accepted and inherits local usb0 scopeId=7.
        val matched = CarPlayBonjourProtocol.selectMatchingAddress(
            candidates = listOf(peerAp0Scoped, unscopedPeerV6),
            localAddress = localUsb0,
            localIfaceName = "usb0",
        ) as? Inet6Address
        assertNotNull(matched)
        assertEquals(7, matched!!.scopeId)
        assertTrue(matched.address.contentEquals(unscopedPeerV6.address))
    }

    @Test
    fun seenBonjourServices_keysOnNameHostPort_evictsOnFailure_andClearsOnReset() {
        val seen = SeenBonjourServices()

        val firstKey = seen.tryClaim("iPhone", "192.168.43.50", 54000)
        assertNotNull(firstKey)
        // Duplicate of same (name, host, port) is suppressed while active.
        assertNull(seen.tryClaim("iPhone", "192.168.43.50", 54000))

        // Reconnect on a new ephemeral port is NOT suppressed even without an mDNS goodbye.
        val newPortKey = seen.tryClaim("iPhone", "192.168.43.50", 54001)
        assertNotNull(newPortKey)

        // Evicting on probe failure allows immediate re-probe of the same (name, host, port).
        seen.release(firstKey!!)
        assertNotNull(seen.tryClaim("iPhone", "192.168.43.50", 54000))

        // Clear (session teardown / requestConnect) resets all remembered endpoints.
        seen.clear()
        assertFalse(seen.contains("iPhone", "192.168.43.50", 54000))
        assertFalse(seen.contains("iPhone", "192.168.43.50", 54001))
        assertNotNull(seen.tryClaim("iPhone", "192.168.43.50", 54000))

        // serviceRemoved / onServiceLost removes all ports for that service name only.
        seen.tryClaim("OtherPhone", "192.168.43.51", 55000)
        seen.removeByName("iPhone")
        assertFalse(seen.contains("iPhone", "192.168.43.50", 54000))
        assertTrue(seen.contains("OtherPhone", "192.168.43.51", 55000))
    }

    @Test
    fun isHttpSuccessStatus_matchesOnly2xxResponses() {
        assertTrue(CarPlayBonjourProtocol.isHttpSuccessStatus("HTTP/1.1 200 OK"))
        assertTrue(CarPlayBonjourProtocol.isHttpSuccessStatus("HTTP/1.0 204 No Content"))
        assertFalse(CarPlayBonjourProtocol.isHttpSuccessStatus("HTTP/1.1 403 Forbidden"))
        assertFalse(CarPlayBonjourProtocol.isHttpSuccessStatus("HTTP/1.1 503 Service Unavailable"))
        assertFalse(CarPlayBonjourProtocol.isHttpSuccessStatus(null))
    }

    @Test
    fun tcpLiveness_enablesKeepAliveAndHandlesJvmWithoutThrowing() {
        val messages = ArrayList<String>()
        Socket().use { socket ->
            TcpLiveness.configure(socket) { messages += it }
            assertTrue("SO_KEEPALIVE must always be enabled", socket.keepAlive)
            assertTrue("Diagnostic callback should record tuning outcome", messages.isNotEmpty())
        }
    }
}
