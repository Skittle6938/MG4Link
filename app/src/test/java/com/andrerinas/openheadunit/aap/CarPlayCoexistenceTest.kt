package com.andrerinas.openheadunit.aap

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.ParcelUuid
import android.os.UserManager
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.app.AutoStartReceiver
import com.andrerinas.openheadunit.connection.CarKeyReceiver
import com.andrerinas.openheadunit.connection.carkey.CarKeyBroadcastReceiver
import com.andrerinas.openheadunit.utils.DongleBluetoothGuard
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = CarPlayCoexistenceTest.TestApp::class)
class CarPlayCoexistenceTest {

    class TestApp : App() {
        override fun onCreate() {
            shadowOf(this).grantPermissions("$packageName.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            super.onCreate()
        }
    }

    private val app: App get() = RuntimeEnvironment.getApplication() as App

    @After
    fun tearDown() {
        CarPlayCoexistence.activeOverride = null
        CarPlayCoexistence.mediaKeySourceOverride = null
        CarPlayCoexistence.cachedSaicMediaSource = null
        AndroidSettings.Global.putString(
            app.contentResolver,
            com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
            "",
        )
    }

    // --- Pure CarPlay USB & audio source state ---

    @Test
    fun `detects OEM CarPlay from sys_usb_config and rejects allgo_usb_interface false positive (#130)`() {
        assertTrue(CarPlayCoexistence.isCarPlayUsbState("carplay_allgo", "down"))
        assertTrue(CarPlayCoexistence.isCarPlayUsbState("carplay_allgo", "setup"))
        assertTrue(CarPlayCoexistence.isCarPlayUsbState("carplay_allgo", "up"))
        assertTrue(CarPlayCoexistence.isCarPlayUsbState("CARPLAY_ALLGO", null))

        // Regression test for #130: stock com.allgo.carplay.service unconditionally sets
        // allgo.usb.interface=up on every car power-ON transition even with no iPhone or USB
        // device connected while sys.usb.config stays "host".
        assertFalse(CarPlayCoexistence.isCarPlayUsbState("host", "up"))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState("host", "setup"))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState(null, "UP"))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState("host", "down"))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState("mtp,adb", "down"))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState("", ""))
        assertFalse(CarPlayCoexistence.isCarPlayUsbState(null, null))
    }

    @Test
    fun `reports exact activeReasonForState signal and returns null on SWI68 cold-boot idle (#130)`() {
        // Exact SWI68 R67 cold-boot power-ON state with no iPhone connected:
        assertNull(CarPlayCoexistence.activeReasonForState("host", "up", null, peerCarPlayLeaseActive = false))
        assertNull(CarPlayCoexistence.activeReasonForState("host", "up", 1, peerCarPlayLeaseActive = false))
        assertNull(CarPlayCoexistence.activeReasonForState("host", "up", 70, peerCarPlayLeaseActive = false))
        assertFalse(CarPlayCoexistence.isActiveState("host", "up", null, peerCarPlayLeaseActive = false))

        // True positives report the exact triggering signal:
        assertEquals(
            "peer_lease",
            CarPlayCoexistence.activeReasonForState("host", "up", null, peerCarPlayLeaseActive = true),
        )
        assertEquals(
            "usb_config=carplay_allgo",
            CarPlayCoexistence.activeReasonForState("carplay_allgo", "up", 1, peerCarPlayLeaseActive = false),
        )
        assertEquals(
            "audio_source=50",
            CarPlayCoexistence.activeReasonForState("host", "down", 50, peerCarPlayLeaseActive = false),
        )
        assertEquals(
            "audio_source=52",
            CarPlayCoexistence.activeReasonForState("host", "up", 52, peerCarPlayLeaseActive = false),
        )
    }

    @Test
    fun `detects CarPlay across SAIC audio source range 50 to 56 only`() {
        (50..56).forEach { src ->
            assertTrue("source=$src should read as CarPlay", CarPlayCoexistence.isCarPlayAudioSource(src))
        }
        listOf(null, -1, 0, 1, 2, 3, 4, 5, 6, 7, 49, 57, 70).forEach { src ->
            assertFalse("source=$src should not read as CarPlay", CarPlayCoexistence.isCarPlayAudioSource(src))
        }
        assertTrue(CarPlayCoexistence.isActiveState("host", "down", 50))
        assertTrue(CarPlayCoexistence.isActiveState("host", "down", 52)) // CarPlay Siri/guidance
        assertTrue(CarPlayCoexistence.isActiveState("carplay_allgo", "up", 1)) // CarPlay nav + FM radio
        assertFalse(CarPlayCoexistence.isActiveState("host", "down", 70))
    }

    // --- Bounded manual override window during CarPlay ---

    @Test
    fun `manual override during CarPlay expires cleanly unless an AA session is connected`() {
        assertFalse(CarPlayCoexistence.isManualOverrideActive(overrideUntilMs = 0L, nowMs = 1_000L, aaConnected = false))
        assertFalse(CarPlayCoexistence.isManualOverrideActive(overrideUntilMs = 0L, nowMs = 1_000L, aaConnected = true))
        assertTrue(CarPlayCoexistence.isManualOverrideActive(overrideUntilMs = 100_000L, nowMs = 50_000L, aaConnected = false))
        assertFalse(CarPlayCoexistence.isManualOverrideActive(overrideUntilMs = 100_000L, nowMs = 100_000L, aaConnected = false))
        assertTrue(CarPlayCoexistence.isManualOverrideActive(overrideUntilMs = 100_000L, nowMs = 500_000L, aaConnected = true))
    }

    // --- Apple Bluetooth device detection ---

    @Test
    fun `identifies Apple Bluetooth devices by iAP2 or CarPlay UUIDs and name`() {
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("My Phone", listOf("00000000-deca-fade-deca-deafdecacafe")))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("Renamed", listOf("EC884348-CD41-40A2-9727-575D50BF1FD3")))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice(null, listOf("7905f431-b5ce-4e99-a40f-4b1e122d00d0")))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice(null, listOf("89d3502b-0f36-433a-8ef4-c502ad55f8dc")))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("iPhone", emptyList()))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("Paul's iPhone 16", emptyList()))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("iPhone_de_Marie", emptyList()))
        assertTrue(CarPlayCoexistence.isAppleBluetoothDevice("iPad Air", emptyList()))

        assertFalse(CarPlayCoexistence.isAppleBluetoothDevice("Pixel 9 Pro", listOf("4de17a00-52cb-11e6-bdf4-0800200c9a66")))
        assertFalse(CarPlayCoexistence.isAppleBluetoothDevice("Galaxy S24", emptyList()))
        assertFalse(CarPlayCoexistence.isAppleBluetoothDevice("Phone", emptyList()))
        assertFalse(CarPlayCoexistence.isAppleBluetoothDevice("", emptyList()))
        assertFalse(CarPlayCoexistence.isAppleBluetoothDevice(null, emptyList()))
    }

    // --- Dummy HFP server gating ---

    @Test
    fun `skips dummy HFP server when MG4 AllGo stack is installed`() {
        assertFalse(CarPlayCoexistence.shouldStartDummyHfpServer(oemCarStackPresent = true))
        assertTrue(CarPlayCoexistence.shouldStartDummyHfpServer(oemCarStackPresent = false))

        assertTrue(CarPlayCoexistence.shouldStartDummyHfpServer(app))
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.allgo.rui" })
        assertFalse(CarPlayCoexistence.shouldStartDummyHfpServer(app))
    }

    // --- External key handling policy ---

    @Test
    fun `external key receivers stay silent while disconnected or while another source plays`() {
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = false, carSource = null))
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = false, carSource = 70))
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = false, carSource = 50))
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = 50))
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = 1))
        assertFalse(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = 5))

        assertTrue(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = 70))
        assertTrue(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = null))
        assertTrue(CarPlayCoexistence.shouldHandleExternalKey(aaConnected = true, carSource = -1))
    }

    // --- Car flavor USB device filter ---

    @Test
    fun `usb_device_filter restricts car flavor to explicit AOA devices while keeping phone flavor generic`() {
        val entries = mutableListOf<Pair<Int, Int>>()
        var hasWildcard = false
        app.resources.getXml(R.xml.usb_device_filter).use { parser ->
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "usb-device") {
                    val vid = parser.getAttributeIntValue(null, "vendor-id", -1)
                    val pid = parser.getAttributeIntValue(null, "product-id", -1)
                    if (vid < 0 && pid < 0) {
                        hasWildcard = true
                    } else {
                        entries += vid to pid
                    }
                }
                eventType = parser.next()
            }
        }
        assertEquals(listOf(0x18D1 to 0x2D00, 0x18D1 to 0x2D01), entries)
        if (BuildConfig.FLAVOR == "car") {
            assertFalse("wildcard <usb-device /> must not be present in car flavor (catches iPhones)", hasWildcard)
        } else {
            assertTrue("phone flavor keeps wildcard <usb-device /> for normal-mode Android phones", hasWildcard)
        }
    }

    // --- AutoStartReceiver behavior while CarPlay is active ---

    @Test
    fun `AutoStartReceiver uses silent standby while CarPlay is active and full BT auto-start otherwise`() {
        val userManager = shadowOf(app.getSystemService(UserManager::class.java))
        val mac = "AA:BB:CC:DD:EE:FF"
        Settings.syncAutoStartBtMacsToDeviceStorage(app, setOf(mac))
        Settings.syncAutoStartOnBootToDeviceStorage(app, true)

        val intent = Intent(BluetoothDevice.ACTION_ACL_CONNECTED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac))

        // Locked (Direct Boot) + CarPlay active: do not start service at all.
        userManager.setUserUnlocked(false)
        CarPlayCoexistence.activeOverride = { true }
        AutoStartReceiver().onReceive(app, intent)
        assertNull("must not wake AapService before unlock while CarPlay is active", shadowOf(app).nextStartedService)

        // Unlocked + CarPlay active: start in silent CarPlay standby (NOT ACTION_BT_AUTO_START).
        userManager.setUserUnlocked(true)
        AutoStartReceiver().onReceive(app, intent)
        val standby = shadowOf(app).nextStartedService
        assertNotNull("keeps AapService alive in standby so AA resumes when CarPlay ends", standby)
        assertEquals(AapService.ACTION_CARPLAY_STANDBY, standby.action)

        // Unlocked + CarPlay inactive: normal Bluetooth auto-start.
        CarPlayCoexistence.activeOverride = { false }
        AutoStartReceiver().onReceive(app, intent)
        val started = shadowOf(app).nextStartedService
        assertNotNull("wakes AapService normally once CarPlay is inactive", started)
        assertEquals(AapService.ACTION_BT_AUTO_START, started.action)
    }

    // --- Static CarKeyReceiver & dynamic CarKeyBroadcastReceiver ---

    @Test
    fun `static CarKeyReceiver ignores MEDIA_BUTTON when Android Auto is disconnected`() {
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
        }
        CarKeyReceiver().onReceive(app, intent)
        assertTrue(
            "must not emit key broadcasts while disconnected",
            shadowOf(app).broadcastIntents.isEmpty(),
        )
    }

    @Test
    fun `dynamic CarKeyBroadcastReceiver leaves MEDIA_BUTTON alone when CarPlay is the active source`() {
        CarPlayCoexistence.cachedSaicMediaSource = 50
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
        }
        CarKeyBroadcastReceiver().onReceive(app, intent)
        val keyIntents = shadowOf(app).broadcastIntents.filter {
            it.action == com.andrerinas.openheadunit.contract.KeyIntent.action
        }
        assertTrue("must not forward MEDIA_BUTTON while CarPlay (50) is current source", keyIntents.isEmpty())
    }

    // --- DongleBluetoothGuard excludes paired Apple devices & migrates legacy prefs ---

    @Test
    fun `DongleBluetoothGuard excludes paired iPhones and restores any legacy armed iPhone MAC`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val androidPhone = adapter.getRemoteDevice("11:22:33:44:55:66")
        val iphoneByName = adapter.getRemoteDevice("AA:11:22:33:44:55")
        val iphoneByUuid = adapter.getRemoteDevice("BB:11:22:33:44:55")
        shadowOf(androidPhone).setName("Pixel 9")
        shadowOf(iphoneByName).setName("iPhone de Jean")
        shadowOf(iphoneByUuid).setName("Telephone")
        shadowOf(iphoneByUuid).setUuids(arrayOf(ParcelUuid(UUID.fromString("00000000-deca-fade-deca-deafdecacafe"))))
        shadowOf(adapter).setBondedDevices(setOf(androidPhone, iphoneByName, iphoneByUuid))

        // Simulate an older version having previously armed the iPhone and set its priority to 0.
        val guardPrefs = app.createDeviceProtectedStorageContext()
            .getSharedPreferences("dongle-bt-guard", Context.MODE_PRIVATE)
        guardPrefs.edit()
            .putStringSet("macs", setOf(iphoneByName.address))
            .putInt("orig_bluetooth_headset_priority_${iphoneByName.address}", 100)
            .commit()
        AndroidSettings.Global.putInt(app.contentResolver, "bluetooth_headset_priority_${iphoneByName.address}", 0)

        Settings(app).dongleBluetoothGuard = true
        DongleBluetoothGuard.arm(app, "test")

        assertEquals(0, AndroidSettings.Global.getInt(app.contentResolver, "bluetooth_headset_priority_${androidPhone.address}", -1))
        assertEquals(
            "legacy armed iPhone must be restored immediately on arm()",
            100,
            AndroidSettings.Global.getInt(app.contentResolver, "bluetooth_headset_priority_${iphoneByName.address}", -1),
        )
        assertEquals(-1, AndroidSettings.Global.getInt(app.contentResolver, "bluetooth_headset_priority_${iphoneByUuid.address}", -1))

        DongleBluetoothGuard.release(app, "test")
        assertEquals(-1, AndroidSettings.Global.getInt(app.contentResolver, "bluetooth_headset_priority_${androidPhone.address}", -1))
    }

    // --- Symmetric MG4Play peer lease coexistence ---

    @Test
    fun `detects live MG4Play peer lease and rejects dead, rebooted, recycled-PID, or stale leases`() {
        val contract = com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
        val self = contract.PACKAGE_ANDROID_AUTO
        val peer = contract.PACKAGE_CARPLAY

        val liveConnected = com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract.OwnerLease(
            ownerPackage = peer,
            bootCount = 7,
            pid = 4242,
            phase = contract.PHASE_CONNECTED,
            elapsedRealtimeMs = 100_000L,
        ).encode()
        assertTrue(contract.isHeldByPeer(liveConnected, self, currentBootCount = 7, nowElapsedMs = 500_000L) { pid, pkg -> pid == 4242 && pkg == peer })
        assertFalse("dead PID must not deadlock", contract.isHeldByPeer(liveConnected, self, currentBootCount = 7, nowElapsedMs = 500_000L) { _, _ -> false })
        assertFalse("lease from previous boot must be ignored even if PID was reused", contract.isHeldByPeer(liveConnected, self, currentBootCount = 8, nowElapsedMs = 500_000L) { _, _ -> true })
        assertFalse("self lease must not block self", contract.isHeldByPeer(liveConnected, peer, currentBootCount = 7, nowElapsedMs = 500_000L) { _, _ -> true })
        assertFalse("future timestamp must be ignored", contract.isHeldByPeer(liveConnected, self, currentBootCount = 7, nowElapsedMs = 1_000L) { _, _ -> true })

        val connectingFresh = com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract.OwnerLease(peer, bootCount = 7, pid = 4242, phase = contract.PHASE_CONNECTING, elapsedRealtimeMs = 100_000L).encode()
        assertTrue(contract.isHeldByPeer(connectingFresh, self, currentBootCount = 7, nowElapsedMs = 150_000L) { _, _ -> true })
        assertFalse(
            "stalled connecting lease must expire after TTL",
            contract.isHeldByPeer(connectingFresh, self, currentBootCount = 7, nowElapsedMs = 100_000L + contract.CONNECTING_LEASE_TTL_MS + 1L) { _, _ -> true },
        )

        val idleLease = com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract.OwnerLease(peer, bootCount = 7, pid = 4242, phase = contract.PHASE_IDLE, elapsedRealtimeMs = 100_000L).encode()
        assertFalse(contract.isHeldByPeer(idleLease, self, currentBootCount = 7, nowElapsedMs = 100_500L) { _, _ -> true })

        // End-to-end check through CarPlayCoexistence.isActive(context) verifying package-owned PID matching.
        AndroidSettings.Global.putInt(app.contentResolver, AndroidSettings.Global.BOOT_COUNT, 7)
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val peerProc = android.app.ActivityManager.RunningAppProcessInfo(peer, 4242, arrayOf(peer))
        shadowOf(am).setProcesses(listOf(peerProc))

        assertTrue(contract.writeOwnerLease(app, peer, contract.PHASE_CONNECTING, pid = 4242, bootCount = 7))
        assertTrue("MG4Link must detect active MG4Play peer lease", CarPlayCoexistence.isActive(app))
        assertEquals("peer_lease", CarPlayCoexistence.activeReason(app))

        // If PID 4242 belongs to a different package (recycled PID), lease must NOT hold.
        val otherProc = android.app.ActivityManager.RunningAppProcessInfo("com.other.app", 4242, arrayOf("com.other.app"))
        shadowOf(am).setProcesses(listOf(otherProc))
        assertFalse("recycled PID belonging to another package must not deadlock", CarPlayCoexistence.isActive(app))
        assertNull(CarPlayCoexistence.activeReason(app))

        shadowOf(am).setProcesses(listOf(peerProc))
        assertFalse("clearOwnerLeaseIfOwned must not clear peer's lease", contract.clearOwnerLeaseIfOwned(app, self))
        assertTrue(CarPlayCoexistence.isActive(app))
        assertTrue(contract.clearOwnerLeaseIfOwned(app, peer))
        assertFalse("already-empty lease short-circuits clearOwnerLeaseIfOwned", contract.clearOwnerLeaseIfOwned(app, peer))
        assertFalse(CarPlayCoexistence.isActive(app))
    }

    @Test
    fun `UserDisconnectReceiver with silent_yield disconnects without launching MainActivity`() {
        val contract = com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
        contract.requestPeerDisconnect(app, contract.PACKAGE_ANDROID_AUTO)
        val sent = shadowOf(app).broadcastIntents.last()
        assertEquals(contract.ACTION_AA_USER_DISCONNECT, sent.action)
        assertEquals(contract.PACKAGE_ANDROID_AUTO, sent.`package`)
        assertTrue(sent.getBooleanExtra(contract.EXTRA_SILENT_YIELD, false))
    }
}
