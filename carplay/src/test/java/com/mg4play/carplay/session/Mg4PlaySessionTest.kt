package com.mg4play.carplay.session

import com.allgo.carplay.service.CarPlayService
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4PlaySessionTest {

    @Test
    fun networkPolicy_prefersIpv6OnSwi132AndSwi133AndIpv4OnSwi68Swi69Swi131() {
        val v4 = "192.168.43.1"
        val v6Unscoped = "fe80::1234:56ff:fe78:9abc"
        val v6Scoped = "$v6Unscoped%ap0"

        for (gen in listOf(FirmwareInfo.Gen.SWI132, FirmwareInfo.Gen.SWI133)) {
            assertTrue(Mg4NetworkPolicy.preferIpv6ForWireless(gen))
            assertEquals(listOf(v6Unscoped), Mg4NetworkPolicy.selectAdvertisedIps(gen, v4, v6Unscoped))
            assertEquals(listOf(v4), Mg4NetworkPolicy.selectAdvertisedIps(gen, v4, null))
            assertEquals(v6Scoped, Mg4NetworkPolicy.selectPrimaryBonjourHost(gen, v4, v6Scoped))
        }

        for (gen in listOf(FirmwareInfo.Gen.SWI68, FirmwareInfo.Gen.SWI69, FirmwareInfo.Gen.SWI131, FirmwareInfo.Gen.SWI165, FirmwareInfo.Gen.UNKNOWN)) {
            assertFalse(Mg4NetworkPolicy.preferIpv6ForWireless(gen))
            assertEquals(listOf(v4), Mg4NetworkPolicy.selectAdvertisedIps(gen, v4, v6Unscoped))
            assertEquals(listOf(v6Unscoped), Mg4NetworkPolicy.selectAdvertisedIps(gen, null, v6Unscoped))
            assertEquals(emptyList<String>(), Mg4NetworkPolicy.selectAdvertisedIps(gen, null, null))
            assertEquals(v4, Mg4NetworkPolicy.selectPrimaryBonjourHost(gen, v4, v6Scoped))
        }

        assertEquals(36, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 1, apChannel = 0))
        assertEquals(6, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 0, apChannel = 0))
        assertEquals(44, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 1, apChannel = 44))
        assertEquals("MG4-AP", Mg4NetworkPolicy.unquote("\"MG4-AP\""))
    }

    @Test
    fun networkPolicy_mapsAuthTypesAndValidatesBssidMacs() {
        assertEquals(Iap2WirelessSecurity.NONE, Mg4NetworkPolicy.securityFromLegacyAuthType(0, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, Mg4NetworkPolicy.securityFromLegacyAuthType(1, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, Mg4NetworkPolicy.securityFromLegacyAuthType(4, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.NONE, Mg4NetworkPolicy.securityFromLegacyAuthType(4, hasPassphrase = false))
        assertEquals(Iap2WirelessSecurity.WPA3_ONLY, Mg4NetworkPolicy.securityFromLegacyAuthType(8, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, Mg4NetworkPolicy.securityFromLegacyAuthType(null, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.NONE, Mg4NetworkPolicy.securityFromLegacyAuthType(null, hasPassphrase = false))

        assertEquals(Iap2WirelessSecurity.NONE, Mg4NetworkPolicy.securityFromSoftApType(0, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, Mg4NetworkPolicy.securityFromSoftApType(1, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA3_TRANSITION, Mg4NetworkPolicy.securityFromSoftApType(2, hasPassphrase = true))
        assertEquals(Iap2WirelessSecurity.WPA3_ONLY, Mg4NetworkPolicy.securityFromSoftApType(3, hasPassphrase = true))

        assertEquals("C6:BB:4C:34:D5:DA", Mg4NetworkPolicy.normalizeUsableMac("c6-bb-4c-34-d5-da"))
        assertNull(Mg4NetworkPolicy.parseUsableMacBytes("00:00:00:00:00:00"))
        assertNull(Mg4NetworkPolicy.parseUsableMacBytes("02:00:00:00:00:00"))
        assertNull(Mg4NetworkPolicy.parseUsableMacBytes("01:00:5E:00:00:01")) // multicast
        assertNull(Mg4NetworkPolicy.parseUsableMacBytes("not-a-mac"))

        val snap = Mg4WifiEndpointSnapshot(
            interfaceName = "ap0",
            isHotspotInterface = true,
            ssid = "MG4-AP",
            passphrase = "secret",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipv4 = "192.168.43.1",
            ipv6Scoped = "fe80::c4bb:4cff:fe34:d5da%ap0",
            ipv6Unscoped = "fe80::c4bb:4cff:fe34:d5da",
            preferredBonjourHost = "192.168.43.1",
            advertisedIps = listOf("192.168.43.1"),
            bssidMac = "C6:BB:4C:34:D5:DA",
        )
        val firstBytes = snap.bssidBytes()!!
        assertArrayEquals(
            byteArrayOf(0xC6.toByte(), 0xBB.toByte(), 0x4C, 0x34, 0xD5.toByte(), 0xDA.toByte()),
            firstBytes,
        )
        firstBytes[0] = 0
        assertEquals(0xC6.toByte(), snap.bssidBytes()!![0])
        assertEquals(snap, snap.copy())
    }

    @Test
    fun controller_desiredAirPlayBindHosts_followsPerInterfacePolicy() {
        val apSnapV4 = Mg4WifiEndpointSnapshot(
            interfaceName = "ap0",
            isHotspotInterface = true,
            ssid = "MG4-AP",
            passphrase = "secret",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipv4 = "192.168.43.1",
            ipv6Scoped = "fe80::c4bb:4cff:fe34:d5da%ap0",
            ipv6Unscoped = "fe80::c4bb:4cff:fe34:d5da",
            preferredBonjourHost = "192.168.43.1",
            advertisedIps = listOf("192.168.43.1"),
        )
        val apSnapV6 = apSnapV4.copy(
            preferredBonjourHost = "fe80::c4bb:4cff:fe34:d5da%ap0",
            advertisedIps = listOf("fe80::c4bb:4cff:fe34:d5da"),
        )
        val usb0 = Mg4WiredInterface("usb0", "fe80::aabb:ccff:fedd:eeff%usb0", "fe80::aabb:ccff:fedd:eeff")

        assertEquals(
            listOf("192.168.43.1"),
            Mg4PlayController.desiredAirPlayBindHosts(apSnapV4, wired = null, wirelessEnabled = true),
        )
        assertEquals(
            listOf("192.168.43.1", "fe80::aabb:ccff:fedd:eeff%usb0"),
            Mg4PlayController.desiredAirPlayBindHosts(apSnapV4, wired = usb0, wirelessEnabled = true),
        )
        assertEquals(
            listOf("fe80::aabb:ccff:fedd:eeff%usb0"),
            Mg4PlayController.desiredAirPlayBindHosts(apSnapV4, wired = usb0, wirelessEnabled = false),
        )
        assertEquals(
            listOf("fe80::c4bb:4cff:fe34:d5da%ap0"),
            Mg4PlayController.desiredAirPlayBindHosts(apSnapV6, wired = null, wirelessEnabled = true),
        )
        assertEquals(
            emptyList<String>(),
            Mg4PlayController.desiredAirPlayBindHosts(apSnapV4, wired = null, wirelessEnabled = false),
        )
        assertEquals(
            emptyList<String>(),
            Mg4PlayController.desiredAirPlayBindHosts(snap = null, wired = null, wirelessEnabled = true),
        )
    }

    @Test
    fun wiredUsbMonitor_runUsb0UpCycle_forcesSetupToUpTransition() {
        val writesFromUp = mutableListOf<Pair<String, String>>()
        val sleptFromUp = mutableListOf<Long>()
        assertTrue(
            Mg4WiredUsbMonitor.runUsb0UpCycle(
                currentState = "up",
                writeState = { k, v -> writesFromUp.add(k to v); true },
                sleepMs = { sleptFromUp.add(it) },
                log = {},
            ),
        )
        assertEquals(listOf("allgo.usb.interface" to "setup", "allgo.usb.interface" to "up"), writesFromUp)
        assertEquals(listOf(Mg4WiredUsbMonitor.USB0_UP_CYCLE_DELAY_MS), sleptFromUp)

        val writesFromEmpty = mutableListOf<Pair<String, String>>()
        assertTrue(
            Mg4WiredUsbMonitor.runUsb0UpCycle(
                currentState = "",
                writeState = { k, v -> writesFromEmpty.add(k to v); true },
                sleepMs = {},
                log = {},
            ),
        )
        assertEquals(listOf("allgo.usb.interface" to "setup", "allgo.usb.interface" to "up"), writesFromEmpty)

        val writesFromSetup = mutableListOf<Pair<String, String>>()
        assertTrue(
            Mg4WiredUsbMonitor.runUsb0UpCycle(
                currentState = "setup",
                writeState = { k, v -> writesFromSetup.add(k to v); true },
                sleepMs = {},
                log = {},
            ),
        )
        assertEquals(listOf("allgo.usb.interface" to "up"), writesFromSetup)

        val writesOnInterrupt = mutableListOf<Pair<String, String>>()
        try {
            assertFalse(
                Mg4WiredUsbMonitor.runUsb0UpCycle(
                    currentState = "up",
                    writeState = { k, v -> writesOnInterrupt.add(k to v); true },
                    sleepMs = { throw InterruptedException("stop") },
                    log = {},
                ),
            )
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("allgo.usb.interface" to "setup"), writesOnInterrupt)
        } finally {
            Thread.interrupted()
        }

        val writesOnCancel = mutableListOf<Pair<String, String>>()
        var keepGoing = true
        assertFalse(
            Mg4WiredUsbMonitor.runUsb0UpCycle(
                currentState = "up",
                writeState = { k, v -> writesOnCancel.add(k to v); true },
                sleepMs = { keepGoing = false },
                log = {},
                shouldContinue = { keepGoing },
            ),
        )
        assertEquals(listOf("allgo.usb.interface" to "setup"), writesOnCancel)
    }

    @Test
    fun wiredUsbMonitor_selectsUsb0Ipv6LinkLocal() {
        val picked = Mg4WiredUsbMonitor.selectWiredInterface(
            listOf(
                Mg4WiredUsbMonitor.Candidate("wlan0", "fe80::1"),
                Mg4WiredUsbMonitor.Candidate("usb0", "fe80::aabb:ccff:fedd:eeff%usb0"),
            ),
        )
        assertNotNull(picked)
        assertEquals("usb0", picked!!.name)
        assertEquals("fe80::aabb:ccff:fedd:eeff", picked.ipv6Unscoped)
        assertEquals("fe80::aabb:ccff:fedd:eeff%usb0", picked.ipv6Scoped)

        assertNull(
            Mg4WiredUsbMonitor.selectWiredInterface(
                listOf(Mg4WiredUsbMonitor.Candidate("wlan0", "fe80::1")),
            ),
        )
    }

    @Test
    fun evVehicleProvider_buildsAccurateAppleMapsEvSnapshotAndReturnsNullWithoutSoc() {
        assertNull(
            Mg4EvVehicleProvider.buildSnapshot(
                Mg4EvVehicleProvider.RawReading(
                    socPercent = null,
                    remainingRangeKm = 250,
                    energyKwh = 40f,
                    capacityKwh = 64f,
                    standardRangeKm = 435f,
                    chargePortConnected = false,
                    batteryPowerKw = 0f,
                ),
            ),
        )

        val driving = Mg4EvVehicleProvider.buildSnapshot(
            Mg4EvVehicleProvider.RawReading(
                socPercent = 72.5f,
                remainingRangeKm = 310,
                energyKwh = 44.7f,
                capacityKwh = 61.7f,
                standardRangeKm = 305f, // PROP_RANGE_REMAINING at 72.5% SoC, NOT 100% max range
                chargePortConnected = false,
                batteryPowerKw = 18.0f,
            ),
        )
        assertNotNull(driving)
        assertEquals(310, driving!!.rangeKm)
        assertEquals(44_700L, driving.currentChargeWh)
        assertEquals(61_700L, driving.maxChargeWh)
        assertEquals(428, driving.maxRangeKm) // 310 / 0.725 = 427.58 -> 428 km full-charge estimate
        assertFalse(driving.rangeWarning)
        assertFalse(driving.charging)

        // When remainingRangeKm is absent, standardRangeKm acts as current range (NOT double-scaled by SoC).
        val fallbackRemaining = Mg4EvVehicleProvider.buildSnapshot(
            Mg4EvVehicleProvider.RawReading(
                socPercent = 50.0f,
                remainingRangeKm = null,
                energyKwh = null,
                capacityKwh = 61.7f,
                standardRangeKm = 210f,
                chargePortConnected = false,
                batteryPowerKw = 0f,
            ),
        )
        assertNotNull(fallbackRemaining)
        assertEquals(210, fallbackRemaining!!.rangeKm)
        assertEquals(420, fallbackRemaining.maxRangeKm)

        val lowCharging = Mg4EvVehicleProvider.buildSnapshot(
            Mg4EvVehicleProvider.RawReading(
                socPercent = 12.0f,
                remainingRangeKm = 35,
                energyKwh = null,
                capacityKwh = 61.7f,
                standardRangeKm = null,
                chargePortConnected = true,
                batteryPowerKw = -11.0f,
            ),
        )
        assertNotNull(lowCharging)
        assertTrue(lowCharging!!.rangeWarning)
        assertTrue(lowCharging.charging)
    }

    @Test
    fun nowPlayingParser_accumulatesIncrementalMetadataAndPlaybackUpdates() {
        val parser = Mg4NowPlayingParser()
        val metadataFrame = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                string(1, "Around the World")
                u32(4, 240_000L)
                string(6, "Homework")
                string(12, "Daft Punk")
            }
            group(1) {
                u8(0, 1) // playing
                u32(1, 32_000L)
                string(7, "Apple Music")
            }
        }

        val first = parser.accept(metadataFrame)
        assertNotNull(first)
        assertTrue(first!!.metadataChanged)
        assertTrue(first.playbackChanged)
        assertEquals("Around the World", first.state.title)
        assertEquals("Daft Punk", first.state.artist)
        assertEquals("Homework", first.state.album)
        assertEquals(240_000L, first.state.durationMs)
        assertTrue(first.state.playing)
        assertEquals(32, first.state.elapsedSec)

        // Incremental pause-only frame preserves title/artist/album!
        val pauseFrame = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(1) {
                u8(0, 2) // paused
                u32(1, 45_000L)
            }
        }
        val second = parser.accept(pauseFrame)
        assertNotNull(second)
        assertFalse(second!!.metadataChanged)
        assertTrue(second.playbackChanged)
        assertEquals("Around the World", second.state.title)
        assertFalse(second.state.playing)
        assertEquals(45, second.state.elapsedSec)
    }

    @Test
    fun controllerHelpers_mapAppUrlsDialNumbersAndMacs() {
        assertEquals("music:", Mg4PlayController.appUrlForId(CarPlayService.APP_MUSIC))
        assertEquals("maps:", Mg4PlayController.appUrlForId(CarPlayService.APP_MAPS))
        assertEquals("mobilephone:", Mg4PlayController.appUrlForId(CarPlayService.APP_PHONE))
        assertEquals("nowplaying:", Mg4PlayController.appUrlForId(CarPlayService.APP_NOW_PLAYING))
        assertEquals("", Mg4PlayController.appUrlForId(CarPlayService.APP_HOME))

        assertEquals("+33612345678", Mg4PlayController.sanitizeDialNumber("+33 6 12-34-56-78"))
        assertNull(Mg4PlayController.sanitizeDialNumber("abc---"))

        assertArrayEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            Mg4PlayController.parseMacBytes("aa-bb-cc-dd-ee-ff"),
        )
        assertNull(Mg4PlayController.parseMacBytes("invalid"))

        assertEquals("/dev/ipodout0", Mg4PlayController.resolveWiredDeviceNode("/dev/ipodout0"))
        assertEquals("/dev/ipodout1", Mg4PlayController.resolveWiredDeviceNode(" /dev/ipodout1 "))
        assertEquals("/dev/ipodout0", Mg4PlayController.resolveWiredDeviceNode(""))
        assertEquals("/dev/ipodout0", Mg4PlayController.resolveWiredDeviceNode(null))
        assertEquals("/dev/ipodout0", Mg4PlayController.resolveWiredDeviceNode("/dev/../etc/passwd"))
        assertEquals("/dev/ipodout0", Mg4PlayController.resolveWiredDeviceNode("/tmp/fake"))
    }

    @Test
    fun networkPolicy_preferredIpFamily_apcliExclusion_softApBandAndBssidPriority() {
        val v4 = "192.168.43.1"
        val v6 = "fe80::1234:56ff:fe78:9abc"

        // SWI68/165 prefer IPv4 (transient IPv6-only on ap0 must NOT satisfy hasPreferredIpFamily)
        assertFalse(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI68, ipv4 = null, ipv6Unscoped = v6))
        assertTrue(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI68, ipv4 = v4, ipv6Unscoped = v6))
        assertFalse(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI165, ipv4 = null, ipv6Unscoped = v6))
        assertTrue(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI165, ipv4 = v4, ipv6Unscoped = null))

        // SWI132/133 prefer IPv6 (transient IPv4-only on ap0 must NOT satisfy hasPreferredIpFamily)
        assertFalse(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI132, ipv4 = v4, ipv6Unscoped = null))
        assertTrue(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI132, ipv4 = v4, ipv6Unscoped = v6))
        assertFalse(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI133, ipv4 = v4, ipv6Unscoped = null))
        assertTrue(Mg4NetworkPolicy.hasPreferredIpFamily(FirmwareInfo.Gen.SWI133, ipv4 = null, ipv6Unscoped = v6))

        // MediaTek station apcli* must be excluded while ap0/swlan0/softap0/wlan1 match
        assertFalse(Mg4NetworkPolicy.isHotspotInterfaceName("apcli0"))
        assertFalse(Mg4NetworkPolicy.isHotspotInterfaceName("APCLI1"))
        assertTrue(Mg4NetworkPolicy.isHotspotInterfaceName("ap0"))
        assertTrue(Mg4NetworkPolicy.isHotspotInterfaceName("swlan0"))
        assertTrue(Mg4NetworkPolicy.isHotspotInterfaceName("softap0"))
        assertTrue(Mg4NetworkPolicy.isHotspotInterfaceName("wlan1"))

        // API 30+ dual-band bitmask (3 = 2.4 + 5 GHz) and explicit channels
        assertEquals(36, Mg4NetworkPolicy.channelFromSoftApBandAndChannel(band = 2, channel = 0))
        assertEquals(36, Mg4NetworkPolicy.channelFromSoftApBandAndChannel(band = 3, channel = 0))
        assertEquals(6, Mg4NetworkPolicy.channelFromSoftApBandAndChannel(band = 1, channel = 0))
        assertEquals(44, Mg4NetworkPolicy.channelFromSoftApBandAndChannel(band = 3, channel = 44))

        // BSSID resolution prefers sysfs MAC before EUI-64 fallback and rejects apcli*
        assertEquals(
            "AA:BB:CC:DD:EE:01",
            Mg4SoftApManager.resolveHotspotBssid(
                ifaceName = "ap0",
                readSysfsMac = { "aa:bb:cc:dd:ee:01" },
                readHardwareBytes = { byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60) },
                readIpv6Eui64Mac = { "CC:DD:EE:FF:00:11" },
            ),
        )
        assertEquals(
            "CC:DD:EE:FF:00:11",
            Mg4SoftApManager.resolveHotspotBssid(
                ifaceName = "ap0",
                readSysfsMac = { "02:00:00:00:00:00" },
                readHardwareBytes = { null },
                readIpv6Eui64Mac = { "cc:dd:ee:ff:00:11" },
            ),
        )
        assertNull(
            Mg4SoftApManager.resolveHotspotBssid(
                ifaceName = "apcli0",
                readSysfsMac = { "aa:bb:cc:dd:ee:01" },
                readHardwareBytes = { null },
                readIpv6Eui64Mac = { null },
            ),
        )
    }

    @Test
    fun controller_bonjourTargets_serverBindDiff_andBtCandidateOrdering() {
        val apSnapV4 = Mg4WifiEndpointSnapshot(
            interfaceName = "ap0",
            isHotspotInterface = true,
            ssid = "MG4-AP",
            passphrase = "secret",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipv4 = "192.168.43.1",
            ipv6Scoped = "fe80::c4bb:4cff:fe34:d5da%ap0",
            ipv6Unscoped = "fe80::c4bb:4cff:fe34:d5da",
            preferredBonjourHost = "192.168.43.1",
            advertisedIps = listOf("192.168.43.1"),
        )
        val usb0 = Mg4WiredInterface("usb0", "fe80::aabb:ccff:fedd:eeff%usb0", "fe80::aabb:ccff:fedd:eeff")

        // When wired usb0 is active and no wireless session is running, advertise ONLY usb0 (never dual ap0+usb0 JmDNS).
        val wiredOnly = Mg4PlayController.desiredBonjourTargets(
            snap = apSnapV4,
            wired = usb0,
            wirelessEnabled = true,
            wirelessSessionActive = false,
        )
        assertEquals(1, wiredOnly.size)
        assertEquals("usb0", wiredOnly.single().ifaceName)
        assertEquals("fe80::aabb:ccff:fedd:eeff%usb0", wiredOnly.single().host)

        // When a wireless session is live and USB is plugged in to charge, keep ap0 and avoid usb0 JmDNS hijack.
        val keepWireless = Mg4PlayController.desiredBonjourTargets(
            snap = apSnapV4,
            wired = usb0,
            wirelessEnabled = true,
            wirelessSessionActive = true,
        )
        assertEquals(1, keepWireless.size)
        assertEquals("ap0", keepWireless.single().ifaceName)
        assertEquals("192.168.43.1", keepWireless.single().host)

        // Per-host AirPlay bind diff preserves untouched hosts and replaces wildcard cleanly.
        val fromWildcard = Mg4PlayController.computeAirPlayBindDiff(
            currentLabels = setOf(Mg4PlayController.WILDCARD_BIND_LABEL),
            desiredHosts = listOf("192.168.43.1"),
        )
        assertEquals(listOf("[::]"), fromWildcard.toRemove)
        assertEquals(listOf("192.168.43.1"), fromWildcard.toAdd)

        val addUsb0 = Mg4PlayController.computeAirPlayBindDiff(
            currentLabels = setOf("192.168.43.1"),
            desiredHosts = listOf("192.168.43.1", "fe80::aabb:ccff:fedd:eeff%usb0"),
        )
        assertTrue("ap0 listener must not be torn down when usb0 is added", addUsb0.toRemove.isEmpty())
        assertEquals(listOf("fe80::aabb:ccff:fedd:eeff%usb0"), addUsb0.toAdd)

        val removeUsb0 = Mg4PlayController.computeAirPlayBindDiff(
            currentLabels = setOf("192.168.43.1", "fe80::aabb:ccff:fedd:eeff%usb0"),
            desiredHosts = listOf("192.168.43.1"),
        )
        assertEquals(listOf("fe80::aabb:ccff:fedd:eeff%usb0"), removeUsb0.toRemove)
        assertTrue("ap0 listener must stay untouched when usb0 is removed", removeUsb0.toAdd.isEmpty())

        // BT candidate ordering: ACL-connected Apple first, then disconnected Apple.
        val orderedPlan = Mg4PlayController.selectWirelessCandidates(
            bonded = listOf(
                Mg4PlayController.BtCandidateInfo("AA:00:00:00:00:01", "Pixel 9", emptyList(), connected = true),
                Mg4PlayController.BtCandidateInfo("AA:00:00:00:00:02", "Old iPhone", emptyList(), connected = false),
                Mg4PlayController.BtCandidateInfo("AA:00:00:00:00:03", "Driver iPhone", emptyList(), connected = true),
            ),
            allowManualFallback = false,
        )
        assertEquals(listOf("AA:00:00:00:00:03", "AA:00:00:00:00:02"), orderedPlan.orderedAddresses)
        assertTrue(orderedPlan.sdpFetchAddresses.isEmpty())

        // Renamed iPhone with no cached UUIDs: auto-connect fetches SDP without poking; manual Connect tries fallback; Android excluded.
        val renamedBonded = listOf(
            Mg4PlayController.BtCandidateInfo("BB:00:00:00:00:01", "Galaxy S24", listOf("0000111e-0000-1000-8000-00805f9b34fb"), connected = true),
            Mg4PlayController.BtCandidateInfo("BB:00:00:00:00:02", "Alex's Phone", listOf("0000111e-0000-1000-8000-00805f9b34fb"), connected = true),
            Mg4PlayController.BtCandidateInfo("BB:00:00:00:00:03", "Disconnected Phone", emptyList(), connected = false),
        )
        val autoFallback = Mg4PlayController.selectWirelessCandidates(renamedBonded, allowManualFallback = false)
        assertTrue("Passive auto-connect must not poke unverified devices", autoFallback.orderedAddresses.isEmpty())
        assertEquals(listOf("BB:00:00:00:00:02"), autoFallback.sdpFetchAddresses)

        val manualFallback = Mg4PlayController.selectWirelessCandidates(renamedBonded, allowManualFallback = true)
        assertEquals(listOf("BB:00:00:00:00:02"), manualFallback.orderedAddresses)
        assertEquals(listOf("BB:00:00:00:00:02"), manualFallback.sdpFetchAddresses)

        // Wired physical attach helper & disableBluetooth MAC normalization
        assertTrue(Mg4PlayController.isWiredIphonePhysicallyAttached("carplay_allgo", devNodeExists = true))
        assertFalse(Mg4PlayController.isWiredIphonePhysicallyAttached("carplay_allgo", devNodeExists = false))
        assertFalse(Mg4PlayController.isWiredIphonePhysicallyAttached("host", devNodeExists = true))

        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            Mg4PlayController.normalizeDisableBluetoothMac("aa-bb-cc-dd-ee-ff", null),
        )
        assertEquals(
            "10:20:30:40:50:60",
            Mg4PlayController.normalizeDisableBluetoothMac(
                "",
                byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60),
            ),
        )
    }
}
