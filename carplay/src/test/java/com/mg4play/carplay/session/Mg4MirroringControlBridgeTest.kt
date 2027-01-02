package com.mg4play.carplay.session

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.mg4play.carplay.logging.Mg4PlayLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class Mg4MirroringControlBridgeTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Mg4PlayLog.resetForTests()
    }

    @After
    fun tearDown() {
        Mg4PlayLog.resetForTests()
    }

    @Test
    fun writeInitParcel_marshalsExact25FieldsAndCallbacksBinder() {
        val cbBinder = Binder()
        val parcel = Parcel.obtain()
        try {
            Mg4MirroringControlBridge.writeInitParcel(parcel, cbBinder)
            parcel.setDataPosition(0)

            parcel.enforceInterface(Mg4MirroringControlBridge.SERVICE_DESCRIPTOR)
            assertEquals(1, parcel.readInt()) // non-null RemotableMirroringConfigInfo

            // 1..6: required non-null strings
            assertEquals("SAIC 1.0+", parcel.readString())
            assertEquals("EH32", parcel.readString())
            assertEquals("SWI93-29958-1100R00", parcel.readString())
            assertEquals("1.0", parcel.readString())
            assertEquals("Jiangsu Toppower Automotive Electronics Co., Ltd.", parcel.readString())
            assertEquals("0123456789", parcel.readString())

            // 7..17
            assertEquals(0.toByte(), parcel.readByte()) // mGPRMCDataStatusNotification
            assertEquals(0, parcel.readInt()) // mNowPlayingUpdateInfo
            assertEquals(0, parcel.readInt()) // mCallStateUpdateInfo
            assertEquals(0, parcel.readInt()) // mCallControlUpdateInfo
            assertEquals(0, parcel.readInt()) // mCommunicationUpdateInfo
            assertEquals(0, parcel.readInt()) // mListUpdateInfo
            assertEquals(8, parcel.readInt()) // mLocationInfo
            assertEquals(0, parcel.readInt()) // mVehicleInfo
            assertEquals(4, parcel.readInt()) // mVehicleEngineInfo
            assertEquals(0, parcel.readInt()) // mPowerUpdateInfo
            assertEquals(0, parcel.readInt()) // mNavRouteGuidanceUpdateInfoMask

            // 18..23
            assertEquals(1.toByte(), parcel.readByte()) // mAuthenticationSerialNum
            assertEquals(0, parcel.readInt()) // mDeviceUuidNotificationInfo
            assertEquals(0, parcel.readInt()) // mExternalAccessoryProtocolInfo
            assertEquals(0, parcel.readInt()) // mOOBTPairingInfo
            assertEquals(0, parcel.readInt()) // mAccessoryWifiConfigInfo
            assertEquals(0.toByte(), parcel.readByte()) // mDeviceTransportNotification

            // 24..25
            assertEquals("da8060dca3024193", parcel.readString()) // mProductPlanUUID
            assertEquals(1500, parcel.readInt()) // mAvailableCurrentInfo

            assertSame(cbBinder, parcel.readStrongBinder())
            assertEquals(0, parcel.dataAvail())
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun lifecycle_callsTxInitAndTxDeinitAndNeverCallsTxOpen() {
        val txCodes = CopyOnWriteArrayList<Int>()
        val initLatch = CountDownLatch(1)
        val deinitLatch = CountDownLatch(1)
        val capturedCallbackBinder = AtomicReference<IBinder?>(null)

        val fakeService = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                txCodes.add(code)
                return when (code) {
                    Mg4MirroringControlBridge.TX_INIT -> {
                        data.enforceInterface(Mg4MirroringControlBridge.SERVICE_DESCRIPTOR)
                        assertEquals(1, data.readInt())
                        // Verify all 7 strings are non-null
                        repeat(6) { assertNotNull(data.readString()) }
                        data.readByte()
                        repeat(10) { data.readInt() }
                        data.readByte()
                        repeat(4) { data.readInt() }
                        data.readByte()
                        assertNotNull(data.readString())
                        assertEquals(1500, data.readInt())
                        capturedCallbackBinder.set(data.readStrongBinder())
                        reply?.writeNoException()
                        initLatch.countDown()
                        true
                    }

                    Mg4MirroringControlBridge.TX_DEINIT -> {
                        data.enforceInterface(Mg4MirroringControlBridge.SERVICE_DESCRIPTOR)
                        assertEquals(0, data.dataAvail())
                        reply?.writeNoException()
                        deinitLatch.countDown()
                        true
                    }

                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }

        val ipcExec = Executors.newSingleThreadExecutor()
        val cbExec = Executors.newSingleThreadExecutor()
        val rebindExec = Executors.newSingleThreadScheduledExecutor()
        val bridge = Mg4MirroringControlBridge(
            context = app,
            onDeviceConnected = {},
            onDeviceDisconnected = {},
            ipcExecutor = ipcExec,
            callbackExecutor = cbExec,
            rebindScheduler = rebindExec,
            ownsExecutors = false,
        )
        try {
            bridge.start()
            bridge.serviceConnection.onServiceConnected(
                Mg4MirroringControlBridge.SERVICE_COMPONENT,
                fakeService,
            )
            assertTrue("TX_INIT must complete on background thread", initLatch.await(2, TimeUnit.SECONDS))
            assertSame(bridge.callbacksBinder, capturedCallbackBinder.get())

            bridge.stop()
            assertTrue("TX_DEINIT must complete on stop", deinitLatch.await(2, TimeUnit.SECONDS))

            assertTrue(txCodes.contains(Mg4MirroringControlBridge.TX_INIT))
            assertTrue(txCodes.contains(Mg4MirroringControlBridge.TX_DEINIT))
            assertFalse(
                "TX_OPEN (6) must NEVER be invoked",
                txCodes.contains(Mg4MirroringControlBridge.TX_OPEN),
            )
        } finally {
            rebindExec.shutdownNow()
            ipcExec.shutdownNow()
            cbExec.shutdownNow()
        }
    }

    @Test
    fun callbacksBinder_parsesAll9DeviceFieldsRepliesImmediatelyAndDispatchesAsync() {
        val gate = CountDownLatch(1)
        val connectedLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val connectedDevice = AtomicReference<MirroringDevice?>(null)
        val disconnectedDevice = AtomicReference<MirroringDevice?>(null)
        val callbackThread = AtomicReference<Thread?>(null)

        val ipcExec = Executors.newSingleThreadExecutor()
        val cbExec = Executors.newSingleThreadExecutor()
        val rebindExec = Executors.newSingleThreadScheduledExecutor()
        val bridge = Mg4MirroringControlBridge(
            context = app,
            onDeviceConnected = { dev ->
                callbackThread.set(Thread.currentThread())
                gate.await(2, TimeUnit.SECONDS)
                connectedDevice.set(dev)
                connectedLatch.countDown()
            },
            onDeviceDisconnected = { dev ->
                disconnectedDevice.set(dev)
                disconnectedLatch.countDown()
            },
            ipcExecutor = ipcExec,
            callbackExecutor = cbExec,
            rebindScheduler = rebindExec,
            ownsExecutors = false,
        )
        try {
            bridge.start()

            // INTERFACE_TRANSACTION check
            val ifaceData = Parcel.obtain()
            val ifaceReply = Parcel.obtain()
            try {
                assertTrue(bridge.callbacksBinder.transact(IBinder.INTERFACE_TRANSACTION, ifaceData, ifaceReply, 0))
                assertEquals(Mg4MirroringControlBridge.CALLBACK_DESCRIPTOR, ifaceReply.readString())
            } finally {
                ifaceReply.recycle()
                ifaceData.recycle()
            }

            // CB_ON_DEVICE_CONNECTED must reply BEFORE callback finishes (gate is still closed!).
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(Mg4MirroringControlBridge.CALLBACK_DESCRIPTOR)
                data.writeInt(1)
                data.writeLong(0x1122334455667788L) // handle
                data.writeLong(0x00AABBCCDDEEFF00L) // infoData
                data.writeInt(0) // transport = USB
                data.writeInt(2) // portNum
                data.writeInt(0x05AC) // vendorId
                data.writeInt(0x12A8) // productId
                data.writeString("Test iPhone") // name
                data.writeString("/dev/ipodout0") // node
                data.writeString("SN-987654321") // serialId

                assertTrue(
                    bridge.callbacksBinder.transact(
                        Mg4MirroringControlBridge.CB_ON_DEVICE_CONNECTED,
                        data,
                        reply,
                        0,
                    ),
                )
                reply.readException()
            } finally {
                reply.recycle()
                data.recycle()
            }

            // Transact returned immediately even though gate is still locked.
            assertNull(connectedDevice.get())
            gate.countDown()

            assertTrue(connectedLatch.await(2, TimeUnit.SECONDS))
            assertTrue(
                "Callback must execute off caller thread",
                callbackThread.get() !== Thread.currentThread(),
            )
            val dev = connectedDevice.get()
            assertNotNull(dev)
            assertEquals(0x1122334455667788L, dev!!.handle)
            assertEquals(0x00AABBCCDDEEFF00L, dev.infoData)
            assertEquals(0, dev.transport)
            assertTrue(dev.isUsb)
            assertEquals(2, dev.portNum)
            assertEquals(0x05AC, dev.vendorId)
            assertEquals(0x12A8, dev.productId)
            assertEquals("Test iPhone", dev.name)
            assertEquals("/dev/ipodout0", dev.node)
            assertEquals("SN-987654321", dev.serialId)

            // CB_ON_DEVICE_DISCONNECTED with full device parcel
            val discData = Parcel.obtain()
            val discReply = Parcel.obtain()
            try {
                discData.writeInterfaceToken(Mg4MirroringControlBridge.CALLBACK_DESCRIPTOR)
                discData.writeInt(1)
                discData.writeLong(42L)
                discData.writeLong(0L)
                discData.writeInt(0)
                discData.writeInt(2)
                discData.writeInt(0x05AC)
                discData.writeInt(0x12A8)
                discData.writeString("Test iPhone")
                discData.writeString("/dev/ipodout0")
                discData.writeString("SN-987654321")

                assertTrue(
                    bridge.callbacksBinder.transact(
                        Mg4MirroringControlBridge.CB_ON_DEVICE_DISCONNECTED,
                        discData,
                        discReply,
                        0,
                    ),
                )
                discReply.readException()
            } finally {
                discReply.recycle()
                discData.recycle()
            }

            assertTrue(disconnectedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(42L, disconnectedDevice.get()?.handle)
            assertEquals("/dev/ipodout0", disconnectedDevice.get()?.node)
        } finally {
            bridge.stop()
            rebindExec.shutdownNow()
            ipcExec.shutdownNow()
            cbExec.shutdownNow()
        }
    }

    @Test
    fun sendInit_treatsFalseTransactReturnAsFailureAndSkipsDeinit() {
        val txCodes = CopyOnWriteArrayList<Int>()
        val initCalled = CountDownLatch(1)
        val unhandledService = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                txCodes.add(code)
                if (code == Mg4MirroringControlBridge.TX_INIT) {
                    initCalled.countDown()
                    return false
                }
                return false
            }
        }

        val ipcExec = Executors.newSingleThreadExecutor()
        val cbExec = Executors.newSingleThreadExecutor()
        val rebindExec = Executors.newSingleThreadScheduledExecutor()
        val bridge = Mg4MirroringControlBridge(
            context = app,
            onDeviceConnected = {},
            onDeviceDisconnected = {},
            ipcExecutor = ipcExec,
            callbackExecutor = cbExec,
            rebindScheduler = rebindExec,
            ownsExecutors = false,
        )
        try {
            bridge.start()
            bridge.serviceConnection.onServiceConnected(
                Mg4MirroringControlBridge.SERVICE_COMPONENT,
                unhandledService,
            )
            assertTrue(initCalled.await(2, TimeUnit.SECONDS))
            // Drain ipcExecutor so sendInit completes before stop().
            ipcExec.submit {}.get(2, TimeUnit.SECONDS)
            bridge.stop()

            assertTrue(txCodes.contains(Mg4MirroringControlBridge.TX_INIT))
            assertFalse(
                "TX_DEINIT must not be sent when TX_INIT returned false",
                txCodes.contains(Mg4MirroringControlBridge.TX_DEINIT),
            )
        } finally {
            rebindExec.shutdownNow()
            ipcExec.shutdownNow()
            cbExec.shutdownNow()
        }
    }
}
