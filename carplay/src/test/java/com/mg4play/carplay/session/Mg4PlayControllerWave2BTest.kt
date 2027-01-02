package com.mg4play.carplay.session

import android.app.Application
import android.content.Context
import android.provider.Settings
import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.transport.Iap2IdentificationClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import com.mg4play.carplay.settings.Mg4PlaySettings
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class Mg4PlayControllerWave2BTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.createDeviceProtectedStorageContext()
            .getSharedPreferences("mg4play_identity", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", null)
    }

    @After
    fun tearDown() {
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", null)
    }

    @Test
    fun identityStore_resolvesHardwareBtMacDynamicallyAfterEarlyBootFallback() {
        val store = Mg4IdentityStore(app)
        val initialDeviceId = store.loadOrCreateDeviceId()

        // Early boot before BT is ready: falls back to deviceId.
        val (macEarly, sourceEarly) = store.resolveBluetoothMac(initialDeviceId)
        assertEquals(initialDeviceId, macEarly)
        assertEquals(Mg4IdentityStore.SOURCE_DEVICE_ID_FALLBACK, sourceEarly)

        // Placeholder Android MAC must still be rejected.
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", "02:00:00:00:00:00")
        val (_, sourcePlaceholder) = store.resolveBluetoothMac(initialDeviceId)
        assertEquals(Mg4IdentityStore.SOURCE_DEVICE_ID_FALLBACK, sourcePlaceholder)

        // Once Bluetooth comes up, resolveBluetoothMac dynamically returns the real hardware MAC.
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", "c4:bb:4c:34:d5:db")
        val (macLive, sourceLive) = store.resolveBluetoothMac(initialDeviceId)
        assertEquals("C4:BB:4C:34:D5:DB", macLive)
        assertEquals(Mg4IdentityStore.SOURCE_HARDWARE, sourceLive)

        // With no pairings yet, loadOrCreateDeviceId also upgrades early-boot fallback to hardware MAC.
        assertEquals("C4:BB:4C:34:D5:DB", store.loadOrCreateDeviceId())
        assertNotEquals(initialDeviceId, "C4:BB:4C:34:D5:DB")
    }

    @Test
    fun controller_usesUsbInterface1_dynamicBtMac_nightMode_andMinusOneKeyEventWhenIdle() {
        // Construct controller before Bluetooth MAC is available (early boot).
        val controller = Mg4PlayController(
            context = app,
            mfiProvider = { null },
            mediaBridgeProvider = { null },
            openActivity = {},
        )

        // #8 #1: USB NCM Control interface MUST be 1 (iAP2=0, NCM Control=1, NCM Data=2).
        val wiredId = controller.buildIap2Identification(wireless = null)
        assertEquals(1, wiredId.carPlayUsbInterfaceNumber)

        // #7 #1: onKeyEvent returns -1 when no AirPlay session is active (for any action).
        assertEquals(-1, controller.onKeyEvent(87, Mg4PlayController.RUI_KEY_ACTION_TAP))
        assertEquals(-1, controller.onKeyEvent(87, Mg4PlayController.RUI_KEY_ACTION_PRESS))
        assertEquals(-1, controller.onKeyEvent(87, Mg4PlayController.RUI_KEY_ACTION_RELEASE))

        // #9 #3 & #30 #4: both btMac AND deviceId (pre-pairing) upgrade dynamically once BT comes up!
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", "AA:BB:CC:DD:EE:11")
        val settings = Mg4PlaySettings(app)
        settings.nightMode = Mg4PlaySettings.NightMode.NIGHT

        // #6 #11: AirPlayConfig includes effectiveNightMode(), dynamic btMac, and upgraded deviceId.
        val nightConfig = controller.buildAirPlayConfig(1920, 720, clusterConfig = null)
        assertEquals("AA:BB:CC:DD:EE:11", nightConfig.btMac)
        assertEquals("AA:BB:CC:DD:EE:11", nightConfig.deviceId)
        assertTrue(nightConfig.nightMode)

        // Upgraded deviceId is also reflected in iAP2 identification serialNumber and BonjourTarget.key.
        val upgradedId = controller.buildIap2Identification(wireless = null)
        assertEquals("MG4PLAY-AABBCCDDEE11", upgradedId.serialNumber)

        val snap = Mg4WifiEndpointSnapshot(
            interfaceName = "ap0",
            isHotspotInterface = true,
            ssid = "MG4-AP",
            passphrase = "secret",
            channel = 36,
            security = com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity.WPA_WPA2,
            ipv4 = "192.168.43.1",
            ipv6Scoped = "fe80::1%ap0",
            ipv6Unscoped = "fe80::1",
            preferredBonjourHost = "192.168.43.1",
            advertisedIps = listOf("192.168.43.1"),
        )
        val beforeKey = Mg4PlayController.desiredBonjourTargets(snap, null, true, false, deviceId = "02:11:22:33:44:55").single().key
        val afterKey = Mg4PlayController.desiredBonjourTargets(snap, null, true, false, deviceId = "AA:BB:CC:DD:EE:11").single().key
        assertNotEquals("BonjourTarget.key must change when deviceId upgrades from early-boot fallback", beforeKey, afterKey)

        settings.nightMode = Mg4PlaySettings.NightMode.DAY
        val dayConfig = controller.buildAirPlayConfig(1920, 720, clusterConfig = null)
        assertFalse(dayConfig.nightMode)
    }

    @Test
    fun controller_buildTunnelIdentification_selectsWireless0x0018WithLiveSsidOrWiredUsbProfile() {
        Settings.Secure.putString(app.contentResolver, "bluetooth_address", "C4:BB:4C:34:D5:DB")
        val controller = Mg4PlayController(
            context = app,
            mfiProvider = { null },
            mediaBridgeProvider = { null },
            openActivity = {},
        )
        val liveSoftAp = Mg4WifiEndpointSnapshot(
            interfaceName = "ap0",
            isHotspotInterface = true,
            ssid = "MG4-5G-SoftAP",
            passphrase = "secret",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipv4 = "192.168.43.1",
            ipv6Scoped = "fe80::1%ap0",
            ipv6Unscoped = "fe80::1",
            preferredBonjourHost = "192.168.43.1",
            advertisedIps = listOf("192.168.43.1"),
        )

        // 1) Wireless tunnel with explicit snapshot: uses live BT MAC + SoftAP SSID, emits group(17) & group(24) (0x0018).
        val fallbackCalls = AtomicInteger(0)
        val wirelessId = controller.buildTunnelIdentification(
            wireless = true,
            snapshotOverride = liveSoftAp,
            snapshotFallbackReader = {
                fallbackCalls.incrementAndGet()
                null
            },
        )
        assertEquals(0, fallbackCalls.get())
        val wireless = requireNotNull(wirelessId.wireless)
        assertEquals("C4:BB:4C:34:D5:DB", wireless.bluetoothMac)
        assertEquals("MG4-5G-SoftAP", wireless.ssid)
        val wirelessFrameBody = Iap2BodyReader.of(Iap2IdentificationClient.identificationInformation(wirelessId))
        assertFalse("Wireless AirPlay tunnel must not advertise USBHostTransport", wirelessFrameBody.has(16))
        assertTrue("Wireless AirPlay tunnel must advertise BluetoothTransport", wirelessFrameBody.has(17))
        assertArrayEquals(
            byteArrayOf(0xc4.toByte(), 0xbb.toByte(), 0x4c, 0x34, 0xd5.toByte(), 0xdb.toByte()),
            wirelessFrameBody.group(17).bytes(3),
        )
        assertTrue("Wireless AirPlay tunnel must advertise 0x0018 WirelessCarPlayTransport", wirelessFrameBody.has(24))
        assertEquals("MG4-5G-SoftAP", wirelessFrameBody.group(24).string(1))
        assertFalse(0xae03 in wirelessFrameBody.u16List(6))

        // 2) Wireless tunnel when cached wifiSnapshot is null: queries live SoftAP fallback reader.
        val refreshedId = controller.buildTunnelIdentification(
            wireless = true,
            snapshotOverride = null,
            snapshotFallbackReader = {
                fallbackCalls.incrementAndGet()
                liveSoftAp.copy(ssid = "MG4-Refreshed-AP")
            },
        )
        assertEquals(1, fallbackCalls.get())
        assertEquals("MG4-Refreshed-AP", refreshedId.wireless!!.ssid)

        // 3) Wireless tunnel when no live SSID is available (or contains NUL): falls back to DEFAULT_WIRELESS_SSID.
        val fallbackId = controller.buildTunnelIdentification(
            wireless = true,
            snapshotOverride = liveSoftAp.copy(ssid = "bad\u0000ssid"),
            snapshotFallbackReader = { liveSoftAp.copy(ssid = "   ") },
        )
        assertEquals(Mg4PlayController.DEFAULT_WIRELESS_SSID, fallbackId.wireless!!.ssid)

        // 4) Wired AirPlay tunnel: uses wired USB profile (group 16 iface 1, 0xAE03, no 17/24).
        val wiredId = controller.buildTunnelIdentification(wireless = false, snapshotOverride = liveSoftAp)
        assertNull(wiredId.wireless)
        val wiredFrameBody = Iap2BodyReader.of(Iap2IdentificationClient.identificationInformation(wiredId))
        assertTrue(wiredFrameBody.has(16))
        assertEquals(1, wiredFrameBody.group(16).u8(3))
        assertFalse(wiredFrameBody.has(17))
        assertFalse(wiredFrameBody.has(24))
        assertTrue(0xae03 in wiredFrameBody.u16List(6))
    }
}
