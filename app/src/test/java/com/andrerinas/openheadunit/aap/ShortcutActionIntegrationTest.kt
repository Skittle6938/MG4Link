package com.andrerinas.openheadunit.aap

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.NativeAaHandshakeManager
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.andrerinas.openheadunit.main.ShortcutActionActivity
import com.andrerinas.openheadunit.utils.Settings
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShortcutActionIntegrationTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        CarPlayCoexistence.activeOverride = { false }
        CarPlayCoexistence.mediaKeySourceOverride = null
        AapService.activeInstance = null
        AapService.killProcessOnDestroy = false
        val appInstance = App.provide(app)
        appInstance.commManager.setConnectionStateForTests(CommManager.ConnectionState.Disconnected())
        appInstance.settings.autoStartBluetoothDeviceMacs = emptySet()
        appInstance.settings.phoneHotspotMode = false
        appInstance.settings.connectionModes = setOf(Settings.ConnectionMode.USB, Settings.ConnectionMode.WIFI)
        appInstance.settings.killOnDisconnect = false
        shadowOf(app).clearStartedServices()
        shadowOf(app).clearBroadcastIntents()
        AndroidSettings.Global.putInt(app.contentResolver, Mg4DashContract.GLOBAL_CLIMATE_HOLD, 0)
        AndroidSettings.Global.putString(app.contentResolver, ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER, "")
        ShadowToast.reset()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(100))
    }

    @After
    fun tearDown() {
        CarPlayCoexistence.activeOverride = null
        CarPlayCoexistence.mediaKeySourceOverride = null
        AapService.activeInstance = null
        AapService.killProcessOnDestroy = false
        AndroidSettings.Global.putInt(app.contentResolver, Mg4DashContract.GLOBAL_CLIMATE_HOLD, 0)
        AndroidSettings.Global.putString(app.contentResolver, ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER, "")
        App.provide(app).commManager.setConnectionStateForTests(CommManager.ConnectionState.Disconnected())
        ShadowToast.reset()
    }

    @Test
    fun `ShortcutActionActivity forwards toggle, connect, disconnect, and stop with EXTRA_FROM_SHORTCUT even while busy`() {
        App.provide(app).commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)

        val expectedActions = listOf(
            ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
            ShortcutActionPolicy.ACTION_CONNECT,
            ShortcutActionPolicy.ACTION_DISCONNECT,
            ShortcutActionPolicy.ACTION_STOP_SERVICE,
        )
        for (action in expectedActions) {
            shadowOf(app).clearStartedServices()
            val controller = Robolectric.buildActivity(
                ShortcutActionActivity::class.java,
                Intent(action),
            ).create()
            val forwarded = shadowOf(app).nextStartedService
            assertNotNull("expected AapService intent for $action", forwarded)
            assertEquals(AapService::class.java.name, forwarded!!.component?.className)
            assertEquals(action, forwarded.action)
            assertTrue(forwarded.getBooleanExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, false))
            assertTrue("trampoline activity must finish immediately", controller.get().isFinishing)
        }

        // Unknown action is ignored cleanly.
        shadowOf(app).clearStartedServices()
        Robolectric.buildActivity(
            ShortcutActionActivity::class.java,
            Intent("com.example.UNKNOWN"),
        ).create()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `toggle_connection with no remembered or connected Android phone shows No Android phone found toast`() {
        val service = Robolectric.buildService(AapService::class.java).get()
        service.bondedBtStateProvider = { true to emptyList() }
        service.connectedBtDevicesProvider = { emptyList() }

        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )

        assertEquals(
            app.getString(R.string.shortcut_toast_no_phone),
            ShadowToast.getTextOfLatestToast(),
        )
        assertEquals(ShortcutActionPolicy.NO_TIMESTAMP, service.shortcutConnectRequestedAtMs)
    }

    @Test
    fun `toggle_connection skips connected iPhone and falls back to connected Android BT phone without saving auto-start`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val iphone = adapter.getRemoteDevice("AA:11:22:33:44:55")
        val pixel = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(iphone).setName("Alex's iPhone 16")
        shadowOf(iphone).setUuids(arrayOf(ParcelUuid(UUID.fromString("ec884348-cd41-40a2-9727-575d50bf1fd3"))))
        shadowOf(pixel).setName("Pixel 9")

        val service = Robolectric.buildService(AapService::class.java).get()
        val launched = mutableListOf<Triple<String, Boolean, Boolean>>()
        service.shortcutWirelessLauncher = { mac, linked, forceReinit ->
            launched += Triple(mac, linked, forceReinit)
        }

        // 1. Only iPhone connected -> never pokes iPhone, shows "No Android phone found".
        service.bondedBtStateProvider = { true to listOf(iphone) }
        service.connectedBtDevicesProvider = { listOf(iphone) }
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )
        assertTrue("must never poke an iPhone", launched.isEmpty())
        assertEquals(app.getString(R.string.shortcut_toast_no_phone), ShadowToast.getTextOfLatestToast())
        assertTrue(App.provide(app).settings.autoStartBluetoothDeviceMacs.isEmpty())

        // 2. Both iPhone and Android connected -> pokes Android fallback without persisting auto-start.
        ShadowToast.reset()
        service.bondedBtStateProvider = { true to listOf(iphone, pixel) }
        service.connectedBtDevicesProvider = { listOf(iphone, pixel) }
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            2,
        )
        assertEquals(1, launched.size)
        assertEquals("11:22:33:44:55:66", launched[0].first)
        assertTrue("fallback connected phone should report phoneLinkedNow=true", launched[0].second)
        assertEquals(app.getString(R.string.shortcut_toast_connecting), ShadowToast.getTextOfLatestToast())
        assertTrue(
            "fallback connect must not persist the phone into auto-start settings",
            App.provide(app).settings.autoStartBluetoothDeviceMacs.isEmpty(),
        )
    }

    @Test
    fun `toggle_connection excludes legacy remembered iPhone MAC even when not BT-connected and never overrides CarPlay`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val iphone = adapter.getRemoteDevice("AA:11:22:33:44:55")
        shadowOf(iphone).setName("Ben's iPhone 17")
        shadowOf(iphone).setUuids(arrayOf(ParcelUuid(UUID.fromString("ec884348-cd41-40a2-9727-575d50bf1fd3"))))

        App.provide(app).settings.autoStartBluetoothDeviceMacs = setOf("AA:11:22:33:44:55")
        CarPlayCoexistence.activeOverride = { true }

        val service = Robolectric.buildService(AapService::class.java).get()
        val launched = mutableListOf<String>()
        service.bondedBtStateProvider = { true to listOf(iphone) }
        service.connectedBtDevicesProvider = { emptyList() }
        service.shortcutWirelessLauncher = { mac, _, _ -> launched += mac }

        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )

        assertTrue("must never poke a legacy remembered iPhone MAC", launched.isEmpty())
        assertEquals(app.getString(R.string.shortcut_toast_no_phone), ShadowToast.getTextOfLatestToast())
        assertTrue(
            "must not request CarPlay peer disconnect when no Android phone exists",
            shadowOf(app).broadcastIntents.none { it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT },
        )
    }

    @Test
    fun `toggle_connection debounces within 1_5s while connecting then cancels cleanly after 1_5s`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val pixel = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(pixel).setName("Pixel 9")

        val service = Robolectric.buildService(AapService::class.java).get()
        service.bondedBtStateProvider = { true to listOf(pixel) }
        service.connectedBtDevicesProvider = { listOf(pixel) }
        val inFlightJob = Job()
        service.shortcutWirelessLauncher = { _, _, _ ->
            service.nativeAaPokeJob = inFlightJob
        }

        // First press starts connecting.
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )
        assertTrue(inFlightJob.isActive)
        assertEquals(app.getString(R.string.shortcut_toast_connecting), ShadowToast.getTextOfLatestToast())

        // Second press 500 ms later (< 1.5 s) -> ignored as anti-bounce.
        ShadowToast.reset()
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            2,
        )
        assertTrue("anti-bounce must not cancel in-flight connect", inFlightJob.isActive)
        assertNull("anti-bounce must not show a cancel toast", ShadowToast.getTextOfLatestToast())

        // Third press 1.2 s later (total 1.7 s >= 1.5 s) -> cancels cleanly with toast.
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_200))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            3,
        )
        assertTrue("toggle after debounce window must cancel in-flight connect", inFlightJob.isCancelled)
        assertNull(service.nativeAaPokeJob)
        assertEquals(ShortcutActionPolicy.NO_TIMESTAMP, service.shortcutConnectRequestedAtMs)
        assertEquals(app.getString(R.string.shortcut_toast_cancelled), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `toggle_connection protects recently connected shortcut session for 3s then disconnects`() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val pixel = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(pixel).setName("Pixel 9")
        val commManager = App.provide(app).commManager

        val service = Robolectric.buildService(AapService::class.java).get()
        service.bondedBtStateProvider = { true to listOf(pixel) }
        service.connectedBtDevicesProvider = { listOf(pixel) }
        service.shortcutWirelessLauncher = { _, _, _ -> }

        // Shortcut connect requested at T0.
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )
        assertEquals(app.getString(R.string.shortcut_toast_connecting), ShadowToast.getTextOfLatestToast())

        // Session connects 2 s later; record connected timestamp through the service helper.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        service.markShortcutConnectedIfPending()
        assertEquals(SystemClock.elapsedRealtime(), service.shortcutSessionConnectedAtMs)
        assertEquals(ShortcutActionPolicy.NO_TIMESTAMP, service.shortcutConnectRequestedAtMs)

        // 1 s after Connected (< 3 s grace) -> accidental toggle is ignored, AA stays connected.
        ShadowToast.reset()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            2,
        )
        assertTrue("post-connect grace must keep AA connected", commManager.isConnected)
        assertNull(ShadowToast.getTextOfLatestToast())

        // +2.1 s later (3.1 s after Connected >= 3 s) -> disconnects with toast.
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_100))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            3,
        )
        assertFalse("toggle after grace window must disconnect", commManager.isConnected)
        assertEquals(app.getString(R.string.shortcut_toast_disconnecting), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `dedicated ACTION_DISCONNECT is always immediate even inside debounce and post-connect grace windows`() {
        val commManager = App.provide(app).commManager
        val service = Robolectric.buildService(AapService::class.java).get()

        // 1. Inside 1.5 s connecting debounce -> dedicated disconnect cancels immediately.
        val pendingJob = Job()
        service.nativeAaPokeJob = pendingJob
        service.shortcutConnectRequestedAtMs = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_DISCONNECT)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )
        assertTrue("dedicated disconnect must cancel immediately", pendingJob.isCancelled)
        assertEquals(app.getString(R.string.shortcut_toast_cancelled), ShadowToast.getTextOfLatestToast())

        // 2. Inside 3 s post-connect grace -> dedicated disconnect disconnects immediately.
        ShadowToast.reset()
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        service.shortcutSessionConnectedAtMs = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofMillis(250))
        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_DISCONNECT)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            2,
        )
        assertFalse("dedicated disconnect must never be blocked by grace window", commManager.isConnected)
        assertEquals(app.getString(R.string.shortcut_toast_disconnecting), ShadowToast.getTextOfLatestToast())

        // 3. Internal (non-shortcut) ACTION_DISCONNECT disconnects quietly without shortcut toast.
        ShadowToast.reset()
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        service.onStartCommand(Intent(AapService.ACTION_DISCONNECT), 0, 3)
        assertFalse(commManager.isConnected)
        assertNull("non-shortcut ACTION_DISCONNECT must not show shortcut toast", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `ACTION_CONNECT when already connected keeps session alive and shows already-connected toast`() {
        val commManager = App.provide(app).commManager
        commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)
        val service = Robolectric.buildService(AapService::class.java).get()

        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_CONNECT)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )

        assertTrue(commManager.isConnected)
        assertEquals(
            app.getString(R.string.shortcut_toast_already_connected),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `showShortcutToast from background thread dispatches safely to main looper`() {
        val service = Robolectric.buildService(AapService::class.java).get()
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        Thread {
            try {
                service.showShortcutToast(R.string.shortcut_toast_connecting)
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                done.countDown()
            }
        }.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(error.get())
        ShadowLooper.idleMainLooper()
        assertEquals(
            app.getString(R.string.shortcut_toast_connecting),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `background triggerPoke idle loop does not report isConnectingInFlight or hijack toggle and connect shortcuts`() {
        val service = Robolectric.buildService(AapService::class.java).get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manager = NativeAaHandshakeManager(
                context = service,
                scope = scope,
            )
            // Simulate an idle triggerPoke() retry sleep (pokeJob active, manualPokeActive=false, not mid-attempt).
            val idlePokeJob = Job()
            val pokeJobField = NativeAaHandshakeManager::class.java.getDeclaredField("pokeJob")
            pokeJobField.isAccessible = true
            pokeJobField.set(manager, idlePokeJob)

            assertFalse(
                "idle background triggerPoke sleep must not be treated as an in-flight connect",
                manager.isConnectingInFlight(),
            )

            // Attach manager to AapService and verify toggle_connection + connect_last still connect.
            val managerField = AapService::class.java.getDeclaredField("nativeAaHandshakeManager")
            managerField.isAccessible = true
            managerField.set(service, manager)

            val pixel = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:66")
            shadowOf(pixel).setName("Pixel 9")
            service.bondedBtStateProvider = { true to listOf(pixel) }
            service.connectedBtDevicesProvider = { listOf(pixel) }
            val launched = mutableListOf<String>()
            service.shortcutWirelessLauncher = { mac, _, _ -> launched += mac }

            service.onStartCommand(
                Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                    .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
                0,
                1,
            )
            assertEquals(listOf("11:22:33:44:55:66"), launched)
            assertEquals(app.getString(R.string.shortcut_toast_connecting), ShadowToast.getTextOfLatestToast())

            // After debounce window, connect_last must also still connect while triggerPoke idles.
            ShadowToast.reset()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            service.onStartCommand(
                Intent(ShortcutActionPolicy.ACTION_CONNECT)
                    .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
                0,
                2,
            )
            assertEquals(listOf("11:22:33:44:55:66", "11:22:33:44:55:66"), launched)
            assertEquals(app.getString(R.string.shortcut_toast_connecting), ShadowToast.getTextOfLatestToast())

            // Once manualPokeActive is true with an active pokeJob, isConnectingInFlight() MUST be true.
            val manualFlagField = NativeAaHandshakeManager::class.java.getDeclaredField("manualPokeActive")
            manualFlagField.isAccessible = true
            manualFlagField.setBoolean(manager, true)
            assertTrue(manager.isConnectingInFlight())
            assertTrue(service.isShortcutConnectingInFlight())

            manager.cancelPendingAttempt()
            assertTrue(idlePokeJob.isCancelled)
            assertFalse(manager.isConnectingInFlight())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ACTION_DISCONNECT during activeSilentYield preserves silent yield and skips station restore`() {
        val commManager = App.provide(app).commManager
        val service = Robolectric.buildService(AapService::class.java).get()
        try {
            service.activeSilentYield = true
            commManager.setConnectionStateForTests(CommManager.ConnectionState.Connected)

            service.onStartCommand(
                Intent(ShortcutActionPolicy.ACTION_DISCONNECT)
                    .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
                0,
                1,
            )

            assertTrue("activeSilentYield must remain true on disconnect during CarPlay handoff", service.activeSilentYield)
            assertNull("must not schedule stationRestoreJob during silent yield", service.stationRestoreJob)
            val state = commManager.connectionState.value as CommManager.ConnectionState.Disconnected
            assertTrue("CommManager Disconnected must inherit silentYield=true", state.silentYield)
        } finally {
            service.cancelStationRestore()
        }
    }

    @Test
    fun `ACTION_DISCONNECT cancels usbReconnectFallbackJob and clears early Connecting lease synchronously`() {
        ShadowProcess.setPid(4321)
        val commManager = App.provide(app).commManager
        val service = Robolectric.buildService(AapService::class.java).get()
        try {
            val usbFallback = Job()
            service.usbReconnectFallbackJob = usbFallback
            assertTrue(service.acquireWirelessBringUpLease("shortcut test"))
            ShadowLooper.idleMainLooper()
            commManager.setConnectionStateForTests(CommManager.ConnectionState.Connecting)

            service.onStartCommand(
                Intent(ShortcutActionPolicy.ACTION_DISCONNECT)
                    .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
                0,
                1,
            )

            assertTrue("disconnect must cancel pending USB wireless fallback", usbFallback.isCancelled)
            assertNull(service.usbReconnectFallbackJob)
            assertFalse(commManager.isBusy)
            assertEquals(
                "disconnect from Connecting must release early PHASE_CONNECTING lease synchronously",
                "",
                AndroidSettings.Global.getString(
                    app.contentResolver,
                    ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
                ),
            )
            assertEquals(app.getString(R.string.shortcut_toast_cancelled), ShadowToast.getTextOfLatestToast())
        } finally {
            service.cancelStationRestore()
            service.releaseWirelessBringUpLeaseIfIdle("test cleanup")
        }
    }

    @Test
    fun `toggle_connection ignores wireless connect when climate hold is active`() {
        val pixel = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:66")
        shadowOf(pixel).setName("Pixel 9")
        AndroidSettings.Global.putInt(app.contentResolver, Mg4DashContract.GLOBAL_CLIMATE_HOLD, 1)

        val service = Robolectric.buildService(AapService::class.java).get()
        service.bondedBtStateProvider = { true to listOf(pixel) }
        service.connectedBtDevicesProvider = { listOf(pixel) }
        val launched = mutableListOf<String>()
        service.shortcutWirelessLauncher = { mac, _, _ -> launched += mac }

        service.onStartCommand(
            Intent(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION)
                .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
            0,
            1,
        )

        assertTrue("climate hold must block wireless shortcut connect", launched.isEmpty())
        assertNull("climate hold must not display a false Connecting toast", ShadowToast.getTextOfLatestToast())
        assertEquals(ShortcutActionPolicy.NO_TIMESTAMP, service.shortcutConnectRequestedAtMs)
    }
}
