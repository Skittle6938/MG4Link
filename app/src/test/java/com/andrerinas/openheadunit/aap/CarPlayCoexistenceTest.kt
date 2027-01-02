package com.andrerinas.openheadunit.aap

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.ParcelUuid
import android.os.Parcelable
import android.os.UserManager
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.app.AutoStartReceiver
import com.andrerinas.openheadunit.app.UserDisconnectReceiver
import com.andrerinas.openheadunit.connection.CarKeyReceiver
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.UsbBounceGuard
import com.andrerinas.openheadunit.connection.carkey.CarKeyBroadcastReceiver
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.andrerinas.openheadunit.main.HomeFragment
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.DongleBluetoothGuard
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowSystemClock
import org.xmlpull.v1.XmlPullParser
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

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

    @Before
    fun setUp() {
        ShadowLooper.idleMainLooper()
        shadowOf(app).clearStartedServices()
        shadowOf(app).clearNextStartedActivities()
        shadowOf(app).clearBroadcastIntents()
        while (shadowOf(app).nextStoppedService != null) {
            // drain stopped services queue
        }
    }

    @After
    fun tearDown() {
        CarPlayCoexistence.activeOverride = null
        CarPlayCoexistence.mediaKeySourceOverride = null
        CarPlayCoexistence.cachedSaicMediaSource = null
        AapService.activeInstance = null
        AapService.killProcessOnDestroy = false
        UsbBounceGuard.reset()
        ShadowProcess.reset()
        App.provide(app).settings.killOnDisconnect = false
        App.provide(app).commManager.setConnectionStateForTests(CommManager.ConnectionState.Disconnected())
        ShadowLooper.idleMainLooper()
        shadowOf(app).clearStartedServices()
        shadowOf(app).clearNextStartedActivities()
        shadowOf(app).clearBroadcastIntents()
        while (shadowOf(app).nextStoppedService != null) {
            // drain stopped services queue
        }
        AndroidSettings.Global.putString(
            app.contentResolver,
            ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
            "",
        )
    }

    private fun makeUsbDevice(
        vendorId: Int,
        productId: Int,
        manufacturer: String,
        product: String,
        ifaceClass: Int,
        ifaceSubclass: Int,
        ifaceProtocol: Int,
    ): UsbDevice {
        val intType = Int::class.javaPrimitiveType!!
        val stringType = String::class.java
        val device = UsbDevice::class.java
            .getConstructor(stringType, intType, intType, intType, intType, intType, stringType, stringType, stringType, stringType)
            .newInstance("/dev/bus/usb/002/003", vendorId, productId, 0, 0, 0, manufacturer, product, "1.0", "0123456789")
        val iface = UsbInterface::class.java
            .getConstructor(intType, intType, stringType, intType, intType, intType)
            .newInstance(0, 0, "iface", ifaceClass, ifaceSubclass, ifaceProtocol)
        val config = UsbConfiguration::class.java
            .getConstructor(intType, stringType, intType, intType)
            .newInstance(1, null, 0x80, 250)
        UsbConfiguration::class.java.getMethod("setInterfaces", Array<Parcelable>::class.java)
            .invoke(config, arrayOf<Parcelable>(iface))
        UsbDevice::class.java.getMethod("setConfigurations", Array<Parcelable>::class.java)
            .invoke(device, arrayOf<Parcelable>(config))
        return device
    }

    private fun installLiveMg4PlayLease(phase: String = ProjectionCoexistenceContract.PHASE_CONNECTED) {
        val peer = ProjectionCoexistenceContract.PACKAGE_CARPLAY
        AndroidSettings.Global.putInt(app.contentResolver, AndroidSettings.Global.BOOT_COUNT, 7)
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val peerProc = android.app.ActivityManager.RunningAppProcessInfo(peer, 4242, arrayOf(peer))
        shadowOf(am).setProcesses(listOf(peerProc))
        assertTrue(ProjectionCoexistenceContract.writeOwnerLease(app, peer, phase, pid = 4242, bootCount = 7))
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

        fun nextAapService(): Intent? {
            while (true) {
                val next = shadowOf(app).nextStartedService ?: return null
                if (next.component?.className == AapService::class.java.name) return next
            }
        }

        // Clear any service starts queued by App.onCreate() (e.g. Mg4EnergyProvider -> VehicleService).
        ShadowLooper.idleMainLooper()
        shadowOf(app).clearStartedServices()

        // Locked (Direct Boot) + CarPlay active: do not start service at all.
        userManager.setUserUnlocked(false)
        CarPlayCoexistence.activeOverride = { true }
        AutoStartReceiver().onReceive(app, intent)
        assertNull("must not wake AapService before unlock while CarPlay is active", nextAapService())

        // Unlocked + CarPlay active: start in silent CarPlay standby (NOT ACTION_BT_AUTO_START).
        userManager.setUserUnlocked(true)
        AutoStartReceiver().onReceive(app, intent)
        val standby = nextAapService()
        assertNotNull("keeps AapService alive in standby so AA resumes when CarPlay ends", standby)
        assertEquals(AapService.ACTION_CARPLAY_STANDBY, standby!!.action)

        // Unlocked + CarPlay inactive: normal Bluetooth auto-start.
        CarPlayCoexistence.activeOverride = { false }
        AutoStartReceiver().onReceive(app, intent)
        val started = nextAapService()
        assertNotNull("wakes AapService normally once CarPlay is inactive", started)
        assertEquals(AapService.ACTION_BT_AUTO_START, started!!.action)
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
    fun `UserDisconnectReceiver with silent_yield disconnects without launching MainActivity or triggering killOnDisconnect (#2c)`() {
        val contract = ProjectionCoexistenceContract
        contract.requestPeerDisconnect(app, contract.PACKAGE_ANDROID_AUTO)
        val sent = shadowOf(app).broadcastIntents.last()
        assertEquals(contract.ACTION_AA_USER_DISCONNECT, sent.action)
        assertEquals(contract.PACKAGE_ANDROID_AUTO, sent.`package`)
        assertTrue(sent.getBooleanExtra(contract.EXTRA_SILENT_YIELD, false))

        val service = Robolectric.buildService(AapService::class.java).get()
        AapService.activeInstance = service
        val commManager = App.provide(app).commManager
        val settings = App.provide(app).settings
        settings.killOnDisconnect = true
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        shadowOf(app).clearStartedServices()
        shadowOf(app).clearNextStartedActivities()
        shadowOf(app).clearBroadcastIntents()

        UserDisconnectReceiver().onReceive(app, sent)

        val state = commManager.connectionState.value
        assertTrue("expected Disconnected state, got $state", state is CommManager.ConnectionState.Disconnected)
        val disconnected = state as CommManager.ConnectionState.Disconnected
        assertTrue("silent_yield must mark isUserExit=true so AapProjectionActivity closes", disconnected.isUserExit)
        assertTrue("silent_yield must propagate into Disconnected state", disconnected.silentYield)
        assertTrue("AapService must record activeSilentYield during handoff", service.activeSilentYield)
        assertNull("silent_yield must not pop MainActivity on top of MG4Play", shadowOf(app).nextStartedActivity)

        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse("silent_yield must skip killOnDisconnect process exit", AapService.killProcessOnDestroy)
        assertNull("silent_yield must not stop AapService", shadowOf(app).nextStoppedService)
        val finishBroadcasts = shadowOf(app).broadcastIntents.filter {
            it.action == "com.andrerinas.openheadunit.ACTION_FINISH_ACTIVITIES"
        }
        assertTrue("silent_yield must not broadcast ACTION_FINISH_ACTIVITIES for killOnDisconnect", finishBroadcasts.isEmpty())

        // Silent yield window must expire cleanly and never remain sticky.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        assertFalse("activeSilentYield must expire after the handoff window", service.activeSilentYield)
    }

    @Test
    fun `UserDisconnectReceiver without silent_yield preserves MainActivity launch and killOnDisconnect`() {
        val commManager = App.provide(app).commManager
        val settings = App.provide(app).settings
        settings.killOnDisconnect = true
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        shadowOf(app).clearStartedServices()
        shadowOf(app).clearNextStartedActivities()
        shadowOf(app).clearBroadcastIntents()

        val normalDisconnect = Intent(ProjectionCoexistenceContract.ACTION_AA_USER_DISCONNECT)
        UserDisconnectReceiver().onReceive(app, normalDisconnect)

        val state = commManager.connectionState.value as CommManager.ConnectionState.Disconnected
        assertTrue(state.isUserExit)
        assertFalse("normal disconnect must keep silentYield=false", state.silentYield)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
        assertTrue(
            "normal disconnect with killOnDisconnect must broadcast ACTION_FINISH_ACTIVITIES",
            shadowOf(app).broadcastIntents.any { it.action == "com.andrerinas.openheadunit.ACTION_FINISH_ACTIVITIES" },
        )

        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue("normal disconnect with killOnDisconnect must schedule process exit", AapService.killProcessOnDestroy)
        assertEquals(AapService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
    }

    @Test
    fun `CommManager transportedQuited preserves silentYield and skips killOnDisconnect when racing silent yield (#29 #5)`() {
        val commManager = App.provide(app).commManager
        val settings = App.provide(app).settings
        settings.killOnDisconnect = true
        shadowOf(app).clearBroadcastIntents()

        // Race 1: disconnect(silentYield = true) already set Disconnected(silentYield = true),
        // then the peer socket closes and invokes transportedQuited() before _transport is nulled.
        commManager.setConnectionStateForTests(
            CommManager.ConnectionState.Disconnected(isUserExit = true, silentYield = true),
        )
        commManager.transportedQuited(isClean = false, wasUserExit = false)

        val stateAfterAlreadySilent = commManager.connectionState.value as CommManager.ConnectionState.Disconnected
        assertTrue("must keep silentYield=true", stateAfterAlreadySilent.silentYield)
        assertTrue("must keep isUserExit=true", stateAfterAlreadySilent.isUserExit)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse("must not schedule killOnDisconnect during silentYield race", AapService.killProcessOnDestroy)
        assertNull("must not stop AapService during silentYield race", shadowOf(app).nextStoppedService)
        assertTrue(
            "must not broadcast ACTION_FINISH_ACTIVITIES during silentYield race",
            shadowOf(app).broadcastIntents.none { it.action == "com.andrerinas.openheadunit.ACTION_FINISH_ACTIVITIES" },
        )

        // Race 2: AapService.activeSilentYield is already active right before disconnect() flips state.
        val service = Robolectric.buildService(AapService::class.java).get()
        AapService.activeInstance = service
        service.activeSilentYield = true
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)

        commManager.transportedQuited(isClean = true, wasUserExit = false)

        val stateAfterActiveSilent = commManager.connectionState.value as CommManager.ConnectionState.Disconnected
        assertTrue("must propagate activeSilentYield into Disconnected", stateAfterActiveSilent.silentYield)
        assertTrue("must mark isUserExit=true when yielding silently", stateAfterActiveSilent.isUserExit)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse("must not schedule killOnDisconnect when AapService.activeSilentYield is true", AapService.killProcessOnDestroy)
        assertNull("must not stop AapService when AapService.activeSilentYield is true", shadowOf(app).nextStoppedService)
    }

    // --- #2a: peer_lease must NOT disable shared SoftAP; stock wired CarPlay keeps teardown ---

    @Test
    fun `peer_lease keeps shared SoftAP alive while stock wired CarPlay signals allow teardown (#2a)`() {
        assertFalse(
            "MG4Play peer_lease shares the SoftAP and must NOT disable it",
            CarPlayCoexistence.shouldDisableSoftApForCarPlaySignal(CarPlayCoexistence.REASON_PEER_LEASE),
        )
        assertFalse(CarPlayCoexistence.shouldDisableSoftApForCarPlaySignal(null))
        assertTrue(
            "stock wired CarPlay usb_config may disable SoftAP started by MG4Link",
            CarPlayCoexistence.shouldDisableSoftApForCarPlaySignal("usb_config=carplay_allgo"),
        )
        assertTrue(
            "stock CarPlay audio_source may disable SoftAP started by MG4Link",
            CarPlayCoexistence.shouldDisableSoftApForCarPlaySignal("audio_source=50"),
        )

        // pauseSoftApForCarPlay with peer_lease must cancel any pending stationRestoreJob.
        val service = Robolectric.buildService(AapService::class.java).get()
        try {
            CarPlayCoexistence.activeOverride = { false }
            service.scheduleStationRestore()
            assertTrue("stationRestoreJob should be scheduled while idle", service.stationRestoreJob?.isActive == true)

            CarPlayCoexistence.activeOverride = null
            installLiveMg4PlayLease()
            assertEquals(CarPlayCoexistence.REASON_PEER_LEASE, CarPlayCoexistence.activeReason(app))

            service.pauseSoftApForCarPlay(CarPlayCoexistence.REASON_PEER_LEASE)
            assertNull("peer_lease pause must cancel stationRestoreJob", service.stationRestoreJob)
        } finally {
            service.cancelStationRestore()
        }
    }

    // --- #2b: stationRestoreJob and onDestroy hotspot disable guarded by carPlayHoldsNow & silentYield ---

    @Test
    fun `station restore and hotspot teardown are blocked whenever CarPlay holds or silentYield is active (#2b)`() {
        assertTrue(CarPlayCoexistence.shouldRunStationRestore(commBusy = false, rememberedPhoneLinked = false, carPlayHeld = false, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldRunStationRestore(commBusy = true, rememberedPhoneLinked = false, carPlayHeld = false, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldRunStationRestore(commBusy = false, rememberedPhoneLinked = true, carPlayHeld = false, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldRunStationRestore(commBusy = false, rememberedPhoneLinked = false, carPlayHeld = true, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldRunStationRestore(commBusy = false, rememberedPhoneLinked = false, carPlayHeld = false, silentYield = true))

        assertTrue(CarPlayCoexistence.shouldTearDownHotspot(carPlayHeld = false, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldTearDownHotspot(carPlayHeld = true, silentYield = false))
        assertFalse(CarPlayCoexistence.shouldTearDownHotspot(carPlayHeld = false, silentYield = true))

        val service = Robolectric.buildService(AapService::class.java).get()
        val settings = App.provide(app).settings
        val prevAutoEnable = settings.autoEnableHotspot
        try {
            settings.autoEnableHotspot = true

            // CarPlay holds via peer_lease: scheduleStationRestore is skipped and onDestroy does not disable hotspot.
            installLiveMg4PlayLease()
            service.scheduleStationRestore()
            assertNull("must not schedule stationRestoreJob while CarPlay holds", service.stationRestoreJob)
            assertFalse("onDestroy must not auto-disable SoftAP while CarPlay holds", service.shouldAutoDisableHotspotOnDestroy())

            // Clear peer_lease, test silentYield guard on scheduleStationRestore and onDestroy.
            ProjectionCoexistenceContract.clearOwnerLeaseIfOwned(app, ProjectionCoexistenceContract.PACKAGE_CARPLAY)
            service.activeSilentYield = true
            service.scheduleStationRestore()
            assertNull("must not schedule stationRestoreJob during silent yield", service.stationRestoreJob)
            assertFalse("onDestroy must not auto-disable SoftAP during silent yield", service.shouldAutoDisableHotspotOnDestroy())

            // Once neither CarPlay nor silentYield is active, normal behavior resumes.
            service.activeSilentYield = false
            assertTrue("onDestroy auto-disables SoftAP normally when CarPlay is inactive", service.shouldAutoDisableHotspotOnDestroy())
        } finally {
            settings.autoEnableHotspot = prevAutoEnable
            service.cancelStationRestore()
        }
    }

    // --- #2e: early PHASE_CONNECTING lease during wireless AP bring-up & clean release on abort/yield ---

    @Test
    fun `early wireless bring-up publishes PHASE_CONNECTING only when CarPlay is idle and releases cleanly on abort or silent yield (#2e)`() {
        val contract = ProjectionCoexistenceContract
        ShadowProcess.setPid(1234)
        val service = Robolectric.buildService(AapService::class.java).get()
        AapService.activeInstance = service
        try {
            // While MG4Play holds peer_lease, MG4Link must not claim or overwrite mg4_projection_owner.
            installLiveMg4PlayLease(contract.PHASE_CONNECTING)
            assertFalse("must not acquire early lease while CarPlay holds", service.acquireWirelessBringUpLease("initWifiMode"))
            val stillCarPlay = contract.parseOwnerLease(
                AndroidSettings.Global.getString(app.contentResolver, contract.GLOBAL_PROJECTION_OWNER),
            )
            assertEquals(contract.PACKAGE_CARPLAY, stillCarPlay?.ownerPackage)

            // Once CarPlay is idle, MG4Link publishes PHASE_CONNECTING early before AP bring-up.
            contract.clearOwnerLeaseIfOwned(app, contract.PACKAGE_CARPLAY)
            assertTrue(service.acquireWirelessBringUpLease("initWifiMode"))
            ShadowLooper.idleMainLooper()
            val aaLease = contract.parseOwnerLease(
                AndroidSettings.Global.getString(app.contentResolver, contract.GLOBAL_PROJECTION_OWNER),
            )
            assertNotNull("expected early AA owner lease", aaLease)
            assertEquals(contract.PACKAGE_ANDROID_AUTO, aaLease?.ownerPackage)
            assertEquals(1234, aaLease?.pid)
            assertEquals(contract.PHASE_CONNECTING, aaLease?.phase)

            // Release when connect aborts / returns idle.
            service.releaseWirelessBringUpLeaseIfIdle("initWifiMode idle")
            ShadowLooper.idleMainLooper()
            assertEquals(
                "",
                AndroidSettings.Global.getString(app.contentResolver, contract.GLOBAL_PROJECTION_OWNER),
            )

            // Silent yield broadcast while CommManager is idle (during AP bring-up) clears the early lease immediately.
            assertTrue(service.acquireWirelessBringUpLease("bt auto-start"))
            ShadowLooper.idleMainLooper()
            val silentIntent = Intent(contract.ACTION_AA_USER_DISCONNECT)
                .putExtra(contract.EXTRA_SILENT_YIELD, true)
            UserDisconnectReceiver().onReceive(app, silentIntent)
            ShadowLooper.idleMainLooper()
            assertEquals(
                "",
                AndroidSettings.Global.getString(app.contentResolver, contract.GLOBAL_PROJECTION_OWNER),
            )
            assertTrue(service.activeSilentYield)
        } finally {
            service.releaseWirelessBringUpLeaseIfIdle("test cleanup")
            ShadowLooper.idleMainLooper()
        }
    }

    // --- #6: HomeFragment Apple BT exclusion + AapService USB scan/attach during CarPlay ---

    @Test
    fun `HomeFragment excludes paired Apple Bluetooth devices by name and UUID (#6)`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val iphoneByName = adapter.getRemoteDevice("AA:11:22:33:44:55")
        val iphoneByUuid = adapter.getRemoteDevice("BB:11:22:33:44:55")
        val pixel = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(iphoneByName).setName("Ben's iPhone 17")
        shadowOf(iphoneByUuid).setName("Phone")
        shadowOf(iphoneByUuid).setUuids(arrayOf(ParcelUuid(UUID.fromString("ec884348-cd41-40a2-9727-575d50bf1fd3"))))
        shadowOf(pixel).setName("Pixel 9 Pro")

        // Only iPhones paired -> filtered list is empty (never auto-selects or persists an iPhone).
        assertTrue(HomeFragment.filterNonAppleDevices(listOf(iphoneByName, iphoneByUuid)).isEmpty())

        // Both iPhone (connected) and Pixel (disconnected, not remembered) -> picker contains ONLY Pixel.
        val planWhenOnlyIphoneConnected = HomeFragment.selectWirelessConnectPlan(
            bonded = listOf(iphoneByName, iphoneByUuid, pixel),
            connected = listOf(iphoneByName, iphoneByUuid),
            rememberedMacs = emptyList(),
            wirelessAllowed = { true },
        )
        assertTrue("expected Choose([Pixel]), got $planWhenOnlyIphoneConnected", planWhenOnlyIphoneConnected is HomeFragment.WirelessConnectPlan.Choose)
        assertEquals(listOf(pixel), (planWhenOnlyIphoneConnected as HomeFragment.WirelessConnectPlan.Choose).choices)

        // Both iPhone and Pixel connected -> picks Pixel directly without ambiguity.
        val planWhenBothConnected = HomeFragment.selectWirelessConnectPlan(
            bonded = listOf(iphoneByName, pixel),
            connected = listOf(iphoneByName, pixel),
            rememberedMacs = emptyList(),
            wirelessAllowed = { true },
        )
        assertEquals(HomeFragment.WirelessConnectPlan.Direct(pixel), planWhenBothConnected)

        // Legacy persisted iPhone MAC in rememberedMacs is ignored.
        val planWithLegacyIphoneMac = HomeFragment.selectWirelessConnectPlan(
            bonded = listOf(iphoneByName, pixel),
            connected = emptyList(),
            rememberedMacs = listOf(iphoneByName.address),
            wirelessAllowed = { true },
        )
        assertTrue(planWithLegacyIphoneMac is HomeFragment.WirelessConnectPlan.Choose)
        assertEquals(listOf(pixel), (planWithLegacyIphoneMac as HomeFragment.WirelessConnectPlan.Choose).choices)
    }

    @Test
    fun `USB scan skips passive scans and iPhone attaches during CarPlay, and overrides on explicit Android USB connect (#6)`() {
        assertEquals(
            CarPlayCoexistence.UsbScanAction.SKIP_FOR_CARPLAY,
            CarPlayCoexistence.usbScanAction(force = false, carPlayHeld = true, hasAndroidUsbDevice = true),
        )
        assertEquals(
            CarPlayCoexistence.UsbScanAction.SKIP_FOR_CARPLAY,
            CarPlayCoexistence.usbScanAction(force = true, carPlayHeld = true, hasAndroidUsbDevice = false),
        )
        assertEquals(
            CarPlayCoexistence.UsbScanAction.OVERRIDE_CARPLAY_AND_PROCEED,
            CarPlayCoexistence.usbScanAction(force = true, carPlayHeld = true, hasAndroidUsbDevice = true),
        )
        assertEquals(
            CarPlayCoexistence.UsbScanAction.PROCEED,
            CarPlayCoexistence.usbScanAction(force = false, carPlayHeld = false, hasAndroidUsbDevice = true),
        )

        val service = Robolectric.buildService(AapService::class.java).get()
        val usbManager = app.getSystemService(UsbManager::class.java)
        val iphoneUsb = makeUsbDevice(
            vendorId = 0x05AC,
            productId = 0x12A8,
            manufacturer = "Apple Inc.",
            product = "iPhone",
            ifaceClass = 0x06,
            ifaceSubclass = 0x01,
            ifaceProtocol = 0x01,
        )
        val androidAoaUsb = makeUsbDevice(
            vendorId = 0x18D1,
            productId = 0x2D01,
            manufacturer = "Google",
            product = "Pixel",
            ifaceClass = 0xFF,
            ifaceSubclass = 0xFF,
            ifaceProtocol = 0x00,
        )

        try {
            installLiveMg4PlayLease()
            shadowOf(app).clearBroadcastIntents()

            // 1. iPhone attached on USB must NEVER grant manual override or disconnect MG4Play.
            shadowOf(usbManager).addOrUpdateUsbDevice(iphoneUsb, false)
            service.onUsbAttach(iphoneUsb)
            service.checkAlreadyConnectedUsb(force = true)
            assertTrue("CarPlay must keep holding after iPhone USB attach", service.carPlayHoldsNow())
            assertTrue(
                "iPhone USB attach must not send CARPLAY USER_DISCONNECT",
                shadowOf(app).broadcastIntents.none { it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT },
            )

            // 2. Passive scan (force=false) with an Android AOA device present must stay quiet during CarPlay.
            shadowOf(usbManager).removeUsbDevice(iphoneUsb)
            shadowOf(usbManager).addOrUpdateUsbDevice(androidAoaUsb, false)
            service.checkAlreadyConnectedUsb(force = false)
            assertTrue("passive USB scan must not override active CarPlay", service.carPlayHoldsNow())
            assertTrue(
                "passive USB scan must not send CARPLAY USER_DISCONNECT",
                shadowOf(app).broadcastIntents.none { it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT },
            )

            // 3. Explicit Android USB connect (force=true) grants manual override and asks MG4Play to yield.
            service.checkAlreadyConnectedUsb(force = true)
            assertFalse("explicit Android USB connect must override CarPlay hold", service.carPlayHoldsNow())
            val yieldBroadcast = shadowOf(app).broadcastIntents.firstOrNull {
                it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT
            }
            assertNotNull("explicit Android USB connect must request MG4Play disconnect", yieldBroadcast)
            assertEquals(ProjectionCoexistenceContract.PACKAGE_CARPLAY, yieldBroadcast?.`package`)
            assertTrue(yieldBroadcast?.getBooleanExtra(ProjectionCoexistenceContract.EXTRA_SILENT_YIELD, false) == true)
        } finally {
            service.releaseWirelessBringUpLeaseIfIdle("test cleanup")
        }
    }
}
