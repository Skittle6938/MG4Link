package com.allgo.carplay.service

import android.app.Application
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.allgo.android.carplay.CarPlayClient
import com.mg4play.carplay.AllgoCarPlayMediaBridge
import com.mg4play.carplay.BuildConfig
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CarPlayServiceIpcTest {

    private val directExecutor = object : AbstractExecutorService() {
        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) = command.run()
    }

    @Before
    fun setUp() {
        CarPlayRuiBridge.resetForTests()
        CarPlayRuiBridge.setExecutorForTests(directExecutor)
        CarPlayService.autoStartController = false
        CarPlayService.controllerHooks = null
        CarPlayService.callerAllowedOverride = null
    }

    @After
    fun tearDown() {
        CarPlayService.autoStartController = true
        CarPlayService.controllerHooks = null
        CarPlayService.callerAllowedOverride = null
        CarPlayRuiBridge.resetForTests()
        CarPlayRuiBridge.restoreDefaultExecutorForTests()
    }

    @Test
    fun `CarPlayClient Parcel layout matches stock AllgoCarplay wire order byte-for-byte`() {
        val btMac = CarPlayClient.parseMacString("AA:BB:CC:DD:EE:FF")!!
        val wifiMac = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60)
        val original = CarPlayClient(
            mNativeHandle = 0x1122334455667788L,
            mStatus = CarPlayClient.STATUS_SESSION_STARTED,
            mInfoMask = CarPlayClient.DEFAULT_INFO_MASK,
            mClientID = 99L,
            mType = CarPlayClient.TRANSPORTMODE_USB,
            bluetoothMac = btMac,
            usbMac = null,
            wifiMac = wifiMac,
            mName = "iPhone",
            mDevNode = "usb0",
        )

        // Mutating caller or getter arrays must not affect CarPlayClient's internal copy.
        btMac[0] = 0x00
        original.mBluetoothMac!![1] = 0x00
        assertEquals(0xAA.toByte(), original.mBluetoothMac!![0])
        assertEquals(0xBB.toByte(), original.mBluetoothMac!![1])

        val parcel = Parcel.obtain()
        try {
            original.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)

            assertEquals(0x1122334455667788L, parcel.readLong())
            assertEquals(CarPlayClient.STATUS_SESSION_STARTED, parcel.readInt())
            assertEquals(CarPlayClient.DEFAULT_INFO_MASK, parcel.readInt())
            assertEquals(99L, parcel.readLong())
            assertEquals(CarPlayClient.TRANSPORTMODE_USB, parcel.readInt())
            assertEquals(1, parcel.readInt())
            val readBt = ByteArray(6).also { parcel.readByteArray(it) }
            assertArrayEquals(CarPlayClient.parseMacString("AA:BB:CC:DD:EE:FF"), readBt)
            assertEquals(0, parcel.readInt())
            assertEquals(1, parcel.readInt())
            val readWifi = ByteArray(6).also { parcel.readByteArray(it) }
            assertArrayEquals(wifiMac, readWifi)
            assertEquals("iPhone", parcel.readString())
            assertEquals("usb0", parcel.readString())

            parcel.setDataPosition(0)
            val decoded = CarPlayClient.CREATOR.createFromParcel(parcel)
            assertEquals(original, decoded)
            assertEquals(original.hashCode(), decoded.hashCode())
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun `ICarPlayService handles all key transactions, dispatches hooks, and matches com_allgo_rui codes`() {
        val service = Robolectric.setupService(CarPlayService::class.java)
        val binder = service.onBind(null)

        val receivedKeyEvents = mutableListOf<Pair<Int, Int>>()
        val launchedApps = mutableListOf<Int>()
        val siriModes = mutableListOf<Int>()
        val dialedNumbers = mutableListOf<String>()
        var nightModeState = false
        var paused = false
        var resumed = false
        var stopped = false

        CarPlayService.controllerHooks = object : CarPlayControllerHooks {
            override fun onKeyEvent(keyCode: Int, action: Int): Int {
                receivedKeyEvents += keyCode to action
                return if (action == 1 || action == 2) 1 else 0
            }
            override fun onLaunchApp(appId: Int): Int {
                launchedApps += appId
                return 0
            }
            override fun onLaunchSiri(mode: Int): Int {
                siriModes += mode
                return 0
            }
            override fun onDial(number: String): Int {
                dialedNumbers += number
                return 0
            }
            override fun onPauseCarPlay(pause: Boolean) {
                paused = pause
            }
            override fun onResumeCarPlay() {
                resumed = true
            }
            override fun onNightModeChanged(nightMode: Boolean) {
                nightModeState = nightMode
            }
            override fun onStopSession() {
                stopped = true
            }
            override fun siriStatus(): Int = CarPlayService.SIRI_STATUS_ACTIVE
        }

        val controlEvents = mutableListOf<Pair<Int, CarPlayClient?>>()
        val sessionEvents = mutableListOf<Pair<Int, Int?>>()

        val fakeControlCb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(CarPlayRuiBridge.DESCRIPTOR_CONTROL_CB)
                val client = if (data.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(data) else null
                controlEvents += code to client
                reply?.writeNoException()
                return true
            }
        }
        val fakeSessionCb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(CarPlayRuiBridge.DESCRIPTOR_SESSION_CB)
                val arg = when (code) {
                    CarPlayRuiBridge.TX_SESSION_STARTED -> {
                        if (data.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(data)
                        data.readInt() // screenState
                    }
                    CarPlayRuiBridge.TX_SESSION_CLOSED -> {
                        if (data.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(data)
                        null
                    }
                    CarPlayRuiBridge.TX_PLAYBACK_UPDATE,
                    CarPlayRuiBridge.TX_PHONE_STATE_UPDATE,
                    CarPlayRuiBridge.TX_NATIVE_UI_LAUNCH,
                    -> data.readInt()
                    else -> null
                }
                sessionEvents += code to arg
                reply?.writeNoException()
                return true
            }
        }

        // tx 1: register(controlCb, sessionCb, null)
        transact(binder, CarPlayService.TX_REGISTER, {
            writeStrongBinder(fakeControlCb)
            writeStrongBinder(fakeSessionCb)
            writeStrongBinder(null)
        }) { it.readException() }

        assertFalse(transact(binder, CarPlayService.TX_IS_SESSION_ACTIVE) {
            it.readException()
            it.readInt() != 0
        })

        // Start a wireless session: MUST report mType = TRANSPORTMODE_USB (1) so rui dispatches DEVICE_ADDED,
        // non-null 6B BT MAC, and SCREEN_STATE_BACKGROUND (0) when screen is not yet resumed.
        CarPlayRuiBridge.startSession(phoneName = "TestPhone", bluetoothMac = null, wireless = true)
        val addedClient = controlEvents.single().second
        assertEquals(CarPlayRuiBridge.TX_CLIENT_ADDED, controlEvents.single().first)
        assertEquals(CarPlayClient.TRANSPORTMODE_USB, addedClient?.mType)
        assertArrayEquals(CarPlayClient.defaultBtMac(), addedClient?.mBluetoothMac)
        assertEquals(
            listOf(CarPlayRuiBridge.TX_SESSION_STARTED to CarPlayRuiBridge.SCREEN_STATE_BACKGROUND),
            sessionEvents,
        )

        // Playback start/stop MUST send 3 (started) and 5 (stopped) for RemoteUISessionHandler.
        CarPlayRuiBridge.setPlaybackActive(true)
        CarPlayRuiBridge.setPlaybackActive(false)
        assertTrue(sessionEvents.contains(CarPlayRuiBridge.TX_PLAYBACK_UPDATE to CarPlayRuiBridge.PLAYBACK_STARTED))
        assertTrue(sessionEvents.contains(CarPlayRuiBridge.TX_PLAYBACK_UPDATE to CarPlayRuiBridge.PLAYBACK_STOPPED))

        // tx 9 & tx 15 must handle null reply (FLAG_ONEWAY) safely without NPE.
        val onewayData = Parcel.obtain()
        try {
            onewayData.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            assertTrue(binder.transact(CarPlayService.TX_GET_ACTIVE_CLIENT, onewayData, null, IBinder.FLAG_ONEWAY))
            onewayData.setDataPosition(0)
            assertTrue(binder.transact(CarPlayService.TX_GET_CLIENT_LIST, onewayData, null, IBinder.FLAG_ONEWAY))
        } finally {
            onewayData.recycle()
        }

        // tx 9: getActiveControlClient()
        val activeClient = transact(binder, CarPlayService.TX_GET_ACTIVE_CLIENT) {
            it.readException()
            if (it.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(it) else null
        }
        assertNotNull(activeClient)
        assertEquals("TestPhone", activeClient?.mName)

        // tx 15: getControlClientList()
        val clientListBundle = transact(binder, CarPlayService.TX_GET_CLIENT_LIST) {
            it.readException()
            assertEquals(1, it.readInt())
            Bundle.CREATOR.createFromParcel(it)
        }
        clientListBundle.classLoader = CarPlayClient::class.java.classLoader
        @Suppress("DEPRECATION")
        val clients = clientListBundle.getParcelableArrayList<CarPlayClient>(CarPlayService.BUNDLE_KEY_CLIENT_LIST)
        assertEquals(1, clients?.size)

        // tx 4 (AllGo/MG4Dash convention: 2=tap -> 1, 1=press -> 1, 0=release -> 0), 6, 7, 10, 12, 13, 14, 19, 20, 21
        transact(binder, CarPlayService.TX_DISPATCH_KEY, { writeInt(87); writeInt(2) }) {
            it.readException(); assertEquals(1, it.readInt())
        }
        transact(binder, CarPlayService.TX_DISPATCH_KEY, { writeInt(87); writeInt(1) }) {
            it.readException(); assertEquals(1, it.readInt())
        }
        transact(binder, CarPlayService.TX_DISPATCH_KEY, { writeInt(87); writeInt(0) }) {
            it.readException(); assertEquals(0, it.readInt())
        }
        assertEquals(listOf(87 to 2, 87 to 1, 87 to 0), receivedKeyEvents)

        transact(binder, CarPlayService.TX_LAUNCH_APP, { writeInt(CarPlayService.APP_NOW_PLAYING) }) {
            it.readException(); assertEquals(0, it.readInt())
        }
        assertEquals(listOf(CarPlayService.APP_NOW_PLAYING), launchedApps)

        transact(binder, CarPlayService.TX_LAUNCH_SIRI, { writeInt(CarPlayService.SIRI_BUTTON_DOWN) }) {
            it.readException(); assertEquals(0, it.readInt())
        }
        assertEquals(listOf(CarPlayService.SIRI_BUTTON_DOWN), siriModes)
        assertEquals(CarPlayService.SIRI_STATUS_ACTIVE, transact(binder, CarPlayService.TX_GET_SIRI_STATUS) {
            it.readException(); it.readInt()
        })

        // tx 14: dial rejects null/blank and forwards valid numbers
        assertEquals(-1, transact(binder, CarPlayService.TX_DIAL, { writeString(null) }) {
            it.readException(); it.readInt()
        })
        assertEquals(0, transact(binder, CarPlayService.TX_DIAL, { writeString("+33123456789") }) {
            it.readException(); it.readInt()
        })
        assertEquals(listOf("+33123456789"), dialedNumbers)

        // tx 10: activityChanged(RESUMED) -> onScreenStarted + late register replays FOREGROUND (1)
        transact(binder, CarPlayService.TX_ACTIVITY_CHANGED, { writeInt(CarPlayService.ACTIVITY_RESUMED) }) {
            it.readException()
        }
        assertTrue(sessionEvents.contains(CarPlayRuiBridge.TX_SCREEN_STARTED to null))

        val lateSessionEvents = mutableListOf<Pair<Int, Int?>>()
        val lateSessionCb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(CarPlayRuiBridge.DESCRIPTOR_SESSION_CB)
                val arg = if (code == CarPlayRuiBridge.TX_SESSION_STARTED) {
                    if (data.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(data)
                    data.readInt()
                } else {
                    null
                }
                lateSessionEvents += code to arg
                reply?.writeNoException()
                return true
            }
        }
        CarPlayRuiBridge.register(null, lateSessionCb, null)
        assertEquals(
            listOf(
                CarPlayRuiBridge.TX_SESSION_STARTED to CarPlayRuiBridge.SCREEN_STATE_FOREGROUND,
                CarPlayRuiBridge.TX_SCREEN_STARTED to null,
            ),
            lateSessionEvents,
        )

        transact(binder, CarPlayService.TX_PAUSE_CARPLAY, { writeInt(1) }) { it.readException() }
        assertTrue(paused)
        transact(binder, CarPlayService.TX_RESUME_CARPLAY) { it.readException() }
        assertTrue(resumed)

        val pluginVersion = transact(binder, CarPlayService.TX_GET_PLUGIN_VERSION) {
            it.readException(); it.readString()
        }
        assertEquals("mg4play-${BuildConfig.VERSION_NAME}", pluginVersion)
        transact(binder, CarPlayService.TX_SET_NIGHT_MODE, { writeInt(1) }) { it.readException() }
        assertTrue(nightModeState)

        // tx 8: stopSession -> invokes hook + closes session cleanly
        transact(binder, CarPlayService.TX_STOP_SESSION) { it.readException() }
        assertTrue(stopped)
        assertFalse(CarPlayRuiBridge.isSessionActive())
        assertEquals(CarPlayRuiBridge.TX_CLIENT_REMOVED, controlEvents.last().first)
        assertTrue(sessionEvents.any { it.first == CarPlayRuiBridge.TX_SESSION_CLOSED })

        // tx 22: unregister
        transact(binder, CarPlayService.TX_UNREGISTER, {
            writeStrongBinder(fakeControlCb)
            writeStrongBinder(fakeSessionCb)
            writeStrongBinder(null)
        }) { it.readException() }
        CarPlayRuiBridge.unregister(null, lateSessionCb, null)
        assertEquals(0 to 0, CarPlayRuiBridge.registeredCallbackCounts())
    }

    @Test
    fun `TX_LAUNCH_SIRI, TX_DIAL, and TX_DISPATCH_KEY return -1 when no controller hooks are attached`() {
        val service = Robolectric.setupService(CarPlayService::class.java)
        val binder = service.onBind(null)
        CarPlayRuiBridge.startSession(phoneName = "NoHooks", wireless = true)

        assertEquals(-1, transact(binder, CarPlayService.TX_DISPATCH_KEY, { writeInt(87); writeInt(2) }) {
            it.readException(); it.readInt()
        })
        assertEquals(-1, transact(binder, CarPlayService.TX_LAUNCH_SIRI, { writeInt(CarPlayService.SIRI_BUTTON_DOWN) }) {
            it.readException(); it.readInt()
        })
        assertEquals(-1, transact(binder, CarPlayService.TX_DIAL, { writeString("1234") }) {
            it.readException(); it.readInt()
        })
    }

    @Test
    fun `CarPlayStarter arms CarPlayService on boot, package replace, and MediaTek quick boot`() {
        val app = RuntimeEnvironment.getApplication()
        val starter = CarPlayStarter()
        val actions = listOf(
            android.content.Intent.ACTION_BOOT_COMPLETED,
            android.content.Intent.ACTION_MY_PACKAGE_REPLACED,
            CarPlayStarter.ACTION_QUICKBOOT_POWERON,
            CarPlayStarter.ACTION_MTK_BOOT_IPO,
            CarPlayStarter.ACTION_MTK_QUICKBOOT_POWERON,
        )
        for (action in actions) {
            org.robolectric.Shadows.shadowOf(app).clearStartedServices()
            starter.onReceive(app, android.content.Intent(action))
            val started = org.robolectric.Shadows.shadowOf(app).nextStartedService
            assertNotNull("Expected CarPlayService start for $action", started)
            assertEquals(CarPlayService::class.java.name, started.component?.className)
            assertTrue(started.getBooleanExtra(CarPlayService.EXTRA_FOREGROUND, false))
        }

        org.robolectric.Shadows.shadowOf(app).clearStartedServices()
        starter.onReceive(app, android.content.Intent("com.example.UNRELATED"))
        assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedService)
    }

    @Test
    fun `ICarPlayService rejects unauthorized third-party callers with SecurityException`() {
        val service = Robolectric.setupService(CarPlayService::class.java)
        val binder = service.onBind(null)
        CarPlayService.callerAllowedOverride = { false }

        try {
            transact(binder, CarPlayService.TX_IS_SESSION_ACTIVE) { it.readException() }
            fail("Expected SecurityException for unauthorized caller")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun `AllgoCarPlayMediaBridge uses CarPlay bind action, caps oversized artwork, and closes cleanly`() {
        assertEquals("com.allgo.action.carplayservice", AllgoCarPlayMediaBridge.ACTION_CARPLAY)
        val p = Parcel.obtain()
        try {
            AllgoCarPlayMediaBridge.writeMetadataParcel(p, "Track", "Artist", "Album", byteArrayOf(1, 2, 3), 180_000L)
            p.setDataPosition(0)
            assertEquals("Track", p.readString())
            assertEquals("Album", p.readString())
            assertEquals("Artist", p.readString())
            assertEquals(3, p.readInt())
            assertEquals(3, p.readInt())
            assertArrayEquals(byteArrayOf(1, 2, 3), p.createByteArray())
            assertEquals("Album", p.readString())
            assertEquals(180_000, p.readInt())
            assertEquals(0, p.readInt())
        } finally {
            p.recycle()
        }

        val p2 = Parcel.obtain()
        try {
            AllgoCarPlayMediaBridge.writePlaybackParcel(p2, isPlaying = true, positionSec = 42)
            p2.setDataPosition(0)
            assertEquals(AllgoCarPlayMediaBridge.STATE_PLAYING, p2.readInt())
            assertNull(p2.readString())
            assertEquals(42, p2.readInt())
        } finally {
            p2.recycle()
        }

        val bridge = AllgoCarPlayMediaBridge(RuntimeEnvironment.getApplication())
        bridge.sessionStarted()
        // Oversized artwork is safely dropped rather than throwing TransactionTooLargeException.
        bridge.metadataWithArtBytes("T", "A", "Al", ByteArray(AllgoCarPlayMediaBridge.MAX_ARTWORK_BYTES + 1), 1000L)
        bridge.playback(true, 5)
        bridge.close()
        bridge.sessionStarted() // no-op after close
    }

    private fun <T> transact(
        binder: IBinder,
        code: Int,
        writeArgs: Parcel.() -> Unit = {},
        readReply: (Parcel) -> T,
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            data.writeArgs()
            assertTrue("transact($code) returned false", binder.transact(code, data, reply, 0))
            return readReply(reply)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
