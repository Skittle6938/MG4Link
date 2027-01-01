package com.mg4play.carplay.session

import com.allgo.carplay.service.CarPlayService
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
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
            assertEquals(listOf(v6Unscoped, v4), Mg4NetworkPolicy.selectAdvertisedIps(gen, v4, v6Unscoped))
            assertEquals(v6Scoped, Mg4NetworkPolicy.selectPrimaryBonjourHost(gen, v4, v6Scoped))
        }

        for (gen in listOf(FirmwareInfo.Gen.SWI68, FirmwareInfo.Gen.SWI69, FirmwareInfo.Gen.SWI131, FirmwareInfo.Gen.SWI165, FirmwareInfo.Gen.UNKNOWN)) {
            assertFalse(Mg4NetworkPolicy.preferIpv6ForWireless(gen))
            assertEquals(listOf(v4, v6Unscoped), Mg4NetworkPolicy.selectAdvertisedIps(gen, v4, v6Unscoped))
            assertEquals(v4, Mg4NetworkPolicy.selectPrimaryBonjourHost(gen, v4, v6Scoped))
        }

        assertEquals(36, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 1, apChannel = 0))
        assertEquals(6, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 0, apChannel = 0))
        assertEquals(44, Mg4NetworkPolicy.channelFromBandAndChannel(apBand = 1, apChannel = 44))
        assertEquals("MG4-AP", Mg4NetworkPolicy.unquote("\"MG4-AP\""))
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
}
