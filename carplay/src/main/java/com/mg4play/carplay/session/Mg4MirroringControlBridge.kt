package com.mg4play.carplay.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.mg4play.carplay.logging.Mg4PlayLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Snapshot of stock `com.allgo.iface.mirroringcontrol.RemotableMirroringDevice`.
 *
 * [name] and [serialId] may contain personal identifiers and must never be logged directly.
 */
data class MirroringDevice(
    val handle: Long,
    val infoData: Long,
    val transport: Int,
    val portNum: Int,
    val vendorId: Int,
    val productId: Int,
    val name: String,
    val node: String,
    val serialId: String,
) {
    val isUsb: Boolean get() = transport == Mg4MirroringControlBridge.TRANSPORT_USB
}

/**
 * Minimal AIDL Binder client for MG4's stock `com.allgo.mirroring.control.service.MirroringControlService`.
 *
 * Binding and calling [TX_INIT] registers our [IControllerCallbacks] binder (`sControllerCallback`)
 * so `UsbCarPlayDevice.onRoleswitchCompleted()` does not deadlock waiting for a callback before
 * setting `allgo.usb.interface=up` (`setiface.sh up`) or recovering `sys.usb.config=host` on unplug.
 *
 * **Important**: This bridge deliberately NEVER calls [TX_OPEN] (`6`), which would launch stock
 * `iap2TransportService` on `/dev/ipodout0` and collide with MG4Play's direct iAP2 transport.
 */
class Mg4MirroringControlBridge internal constructor(
    context: Context,
    private val onDeviceConnected: (MirroringDevice) -> Unit,
    private val onDeviceDisconnected: (MirroringDevice?) -> Unit,
    private val ipcExecutor: ExecutorService,
    private val callbackExecutor: ExecutorService,
    private val rebindScheduler: ScheduledExecutorService,
    private val ownsExecutors: Boolean,
) {

    constructor(
        context: Context,
        onDeviceConnected: (MirroringDevice) -> Unit,
        onDeviceDisconnected: (MirroringDevice?) -> Unit,
    ) : this(
        context = context,
        onDeviceConnected = onDeviceConnected,
        onDeviceDisconnected = onDeviceDisconnected,
        ipcExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "mg4play-mirror-ipc").apply { isDaemon = true }
        },
        callbackExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "mg4play-mirror-cb").apply { isDaemon = true }
        },
        rebindScheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "mg4play-mirror-rebind").apply { isDaemon = true }
        },
        ownsExecutors = true,
    )

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val lock = Any()

    private var bound = false
    private var bindAttemptGen = 0L
    private var lostDuringBindGen = -1L
    private var remoteBinder: IBinder? = null
    private var initSucceededBinder: IBinder? = null
    private var deinitSentBinder: IBinder? = null
    private var rebindFuture: ScheduledFuture<*>? = null
    private var rebindDelayMs = INITIAL_REBIND_DELAY_MS

    private val deathRecipient = IBinder.DeathRecipient {
        handleRemoteLost("binderDied")
    }

    internal val callbacksBinder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                INTERFACE_TRANSACTION -> {
                    reply?.writeString(CALLBACK_DESCRIPTOR)
                    true
                }

                CB_ON_DEVICE_CONNECTED -> {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val device = if (data.readInt() != 0) readMirroringDevice(data) else null
                    // Reply immediately so UsbCarPlayDevice can proceed to allgo.usb.interface=up
                    // without waiting for MG4Play's USB/iAP2 bring-up.
                    reply?.writeNoException()
                    if (device != null && running.get()) {
                        dispatchCallback { onDeviceConnected(device) }
                    } else if (device == null) {
                        Mg4PlayLog.w(TAG, "CB_ON_DEVICE_CONNECTED received null device parcel")
                    }
                    true
                }

                CB_ON_DEVICE_DISCONNECTED -> {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val device = if (data.readInt() != 0) readMirroringDevice(data) else null
                    reply?.writeNoException()
                    if (running.get()) {
                        dispatchCallback { onDeviceDisconnected(device) }
                    }
                    true
                }

                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    internal val serviceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!running.get() || service == null) {
                if (!running.get()) unbindSafely()
                return
            }
            val previous = synchronized(lock) {
                cancelRebindLocked()
                val prev = remoteBinder
                remoteBinder = service
                initSucceededBinder = null
                deinitSentBinder = null
                prev
            }
            if (previous != null && previous !== service) {
                runCatching { previous.unlinkToDeath(deathRecipient, 0) }
            }
            runCatching { service.linkToDeath(deathRecipient, 0) }
            Mg4PlayLog.i(TAG, "Connected to MirroringControlService; sending TX_INIT off main thread")
            runCatching {
                ipcExecutor.execute { sendInit(service) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleRemoteLost("onServiceDisconnected")
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        bindServiceNow()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val binderToDeinit: IBinder?
        synchronized(lock) {
            cancelRebindLocked()
            binderToDeinit = remoteBinder
            remoteBinder = null
        }
        if (binderToDeinit != null) {
            runCatching { binderToDeinit.unlinkToDeath(deathRecipient, 0) }
            // Run on ipcExecutor so we serialize behind any in-flight TX_INIT and ensure
            // TX_DEINIT is sent at most once if TX_INIT succeeded.
            val future = runCatching {
                ipcExecutor.submit { sendDeinitIfInitialized(binderToDeinit) }
            }.getOrNull()
            if (future != null) {
                runCatching { future.get(DEINIT_WAIT_MS, TimeUnit.MILLISECONDS) }
            }
        }
        unbindSafely()
        if (ownsExecutors) {
            rebindScheduler.shutdownNow()
            ipcExecutor.shutdownNow()
            callbackExecutor.shutdownNow()
        }
    }

    private fun bindServiceNow() {
        val attemptGen = synchronized(lock) {
            if (bound || !running.get()) return
            cancelRebindLocked()
            ++bindAttemptGen
        }
        val intent = Intent().setComponent(SERVICE_COMPONENT)
        val ok = try {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (sec: SecurityException) {
            // Non-system builds (phone flavor) lack sharedUserId=android.uid.system; log once.
            Mg4PlayLog.w(TAG, "MirroringControlService bind refused (non-system build): ${sec.message}")
            return
        } catch (err: Exception) {
            Mg4PlayLog.w(TAG, "MirroringControlService bindService failed", err)
            synchronized(lock) { scheduleRebindLocked() }
            return
        }

        if (ok) {
            val mustUnbindNow = synchronized(lock) {
                bound = true
                !running.get() || lostDuringBindGen == attemptGen
            }
            if (mustUnbindNow) {
                unbindSafely()
            } else {
                Mg4PlayLog.i(TAG, "Bound MirroringControlService")
            }
        } else {
            Mg4PlayLog.w(TAG, "MirroringControlService bindService returned false; will retry")
            runCatching { appContext.unbindService(serviceConnection) }
            synchronized(lock) { scheduleRebindLocked() }
        }
    }

    private fun sendInit(service: IBinder) {
        if (!running.get()) return
        val stillCurrent = synchronized(lock) { remoteBinder === service }
        if (!stillCurrent) return

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val succeeded = try {
            writeInitParcel(data, callbacksBinder)
            val transacted = service.transact(TX_INIT, data, reply, 0)
            if (!transacted) {
                Mg4PlayLog.w(TAG, "MirroringControlService TX_INIT returned false (unhandled transaction)")
                false
            } else {
                reply.readException()
                true
            }
        } catch (err: Exception) {
            Mg4PlayLog.w(TAG, "MirroringControlService TX_INIT failed", err)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }

        if (succeeded) {
            val stoppedDuringInit = synchronized(lock) {
                initSucceededBinder = service
                if (remoteBinder === service && running.get()) {
                    rebindDelayMs = INITIAL_REBIND_DELAY_MS
                    false
                } else {
                    true
                }
            }
            Mg4PlayLog.i(TAG, "MirroringControlService TX_INIT succeeded")
            if (stoppedDuringInit) {
                sendDeinitIfInitialized(service)
            }
        } else if (running.get()) {
            val shouldRecover = synchronized(lock) { remoteBinder === service }
            if (shouldRecover) {
                handleRemoteLost("TX_INIT failed")
            }
        }
    }

    private fun sendDeinitIfInitialized(service: IBinder) {
        val shouldSend = synchronized(lock) {
            if (initSucceededBinder !== service || deinitSentBinder === service) {
                false
            } else {
                deinitSentBinder = service
                true
            }
        }
        if (!shouldSend) return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            writeDeinitParcel(data)
            val transacted = service.transact(TX_DEINIT, data, reply, 0)
            if (!transacted) {
                Mg4PlayLog.w(TAG, "MirroringControlService TX_DEINIT returned false (unhandled transaction)")
            } else {
                reply.readException()
                Mg4PlayLog.i(TAG, "MirroringControlService TX_DEINIT succeeded")
            }
        } catch (err: Exception) {
            Mg4PlayLog.w(TAG, "MirroringControlService TX_DEINIT failed: ${err.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun handleRemoteLost(reason: String) {
        val oldBinder = synchronized(lock) {
            lostDuringBindGen = bindAttemptGen
            val prev = remoteBinder
            remoteBinder = null
            initSucceededBinder = null
            deinitSentBinder = null
            prev
        }
        if (oldBinder != null) {
            runCatching { oldBinder.unlinkToDeath(deathRecipient, 0) }
        }
        if (!running.get()) return
        Mg4PlayLog.w(TAG, "MirroringControlService lost ($reason); scheduling rebind")
        unbindSafely()
        synchronized(lock) {
            if (running.get()) scheduleRebindLocked()
        }
    }

    private fun unbindSafely() {
        val shouldUnbind = synchronized(lock) {
            val wasBound = bound
            bound = false
            wasBound
        }
        if (shouldUnbind) {
            runCatching { appContext.unbindService(serviceConnection) }
        }
    }

    private fun scheduleRebindLocked() {
        if (!running.get() || rebindScheduler.isShutdown) return
        if (rebindFuture != null && rebindFuture?.isDone == false) return
        val delay = rebindDelayMs
        rebindDelayMs = (rebindDelayMs * 2L).coerceAtMost(MAX_REBIND_DELAY_MS)
        rebindFuture = runCatching {
            rebindScheduler.schedule(
                {
                    synchronized(lock) { rebindFuture = null }
                    if (running.get()) bindServiceNow()
                },
                delay,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
    }

    private fun cancelRebindLocked() {
        rebindFuture?.cancel(false)
        rebindFuture = null
    }

    private fun dispatchCallback(block: () -> Unit) {
        if (callbackExecutor.isShutdown) return
        runCatching {
            callbackExecutor.execute {
                if (!running.get()) return@execute
                runCatching(block).onFailure { err ->
                    Mg4PlayLog.w(TAG, "MirroringControl callback failed", err)
                }
            }
        }
    }

    companion object {
        private const val TAG = "MG4PlayMirror"

        val SERVICE_COMPONENT = ComponentName(
            "com.allgo.mirroring.control.service",
            "com.allgo.mirroring.control.service.MirroringControlService",
        )

        const val SERVICE_DESCRIPTOR = "com.allgo.iface.mirroringcontrol.IMirroringControlService"
        const val CALLBACK_DESCRIPTOR = "com.allgo.iface.mirroringcontrol.IControllerCallbacks"

        const val TX_INIT = IBinder.FIRST_CALL_TRANSACTION + 4 // 5
        internal const val TX_OPEN = IBinder.FIRST_CALL_TRANSACTION + 5 // 6 — NEVER call!
        const val TX_DEINIT = IBinder.FIRST_CALL_TRANSACTION + 7 // 8

        const val CB_ON_DEVICE_CONNECTED = IBinder.FIRST_CALL_TRANSACTION // 1
        const val CB_ON_DEVICE_DISCONNECTED = IBinder.FIRST_CALL_TRANSACTION + 1 // 2

        const val TRANSPORT_USB = 0
        const val TRANSPORT_BT = 1
        const val TRANSPORT_WIFI = 2

        private const val INITIAL_REBIND_DELAY_MS = 1_000L
        private const val MAX_REBIND_DELAY_MS = 30_000L
        private const val DEINIT_WAIT_MS = 300L

        /**
         * Marshals `IMirroringControlService.init(RemotableMirroringConfigInfo, IControllerCallbacks)`.
         *
         * All 7 strings in the 25-field `RemotableMirroringConfigInfo` struct MUST be non-null
         * because stock `nativeInit` calls `strlen`/`strcpy` on each one unconditionally.
         */
        internal fun writeInitParcel(data: Parcel, callbacksBinder: IBinder) {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.writeInt(1) // non-null RemotableMirroringConfigInfo
            // Exact 25 fields of RemotableMirroringConfigInfo.writeToParcel:
            data.writeString("SAIC 1.0+") // 1. mName
            data.writeString("EH32") // 2. mModel
            data.writeString("SWI93-29958-1100R00") // 3. mFwVersion
            data.writeString("1.0") // 4. mHwVersion
            data.writeString("Jiangsu Toppower Automotive Electronics Co., Ltd.") // 5. mManufacturer
            data.writeString("0123456789") // 6. mSerialNum
            data.writeByte(0.toByte()) // 7. mGPRMCDataStatusNotification
            data.writeInt(0) // 8. mNowPlayingUpdateInfo
            data.writeInt(0) // 9. mCallStateUpdateInfo
            data.writeInt(0) // 10. mCallControlUpdateInfo
            data.writeInt(0) // 11. mCommunicationUpdateInfo
            data.writeInt(0) // 12. mListUpdateInfo
            data.writeInt(8) // 13. mLocationInfo
            data.writeInt(0) // 14. mVehicleInfo
            data.writeInt(4) // 15. mVehicleEngineInfo
            data.writeInt(0) // 16. mPowerUpdateInfo
            data.writeInt(0) // 17. mNavRouteGuidanceUpdateInfoMask
            data.writeByte(1.toByte()) // 18. mAuthenticationSerialNum
            data.writeInt(0) // 19. mDeviceUuidNotificationInfo
            data.writeInt(0) // 20. mExternalAccessoryProtocolInfo
            data.writeInt(0) // 21. mOOBTPairingInfo
            data.writeInt(0) // 22. mAccessoryWifiConfigInfo
            data.writeByte(0.toByte()) // 23. mDeviceTransportNotification
            data.writeString("da8060dca3024193") // 24. mProductPlanUUID
            data.writeInt(1500) // 25. mAvailableCurrentInfo
            data.writeStrongBinder(callbacksBinder)
        }

        internal fun writeDeinitParcel(data: Parcel) {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
        }

        internal fun readMirroringDevice(data: Parcel): MirroringDevice = MirroringDevice(
            handle = data.readLong(),
            infoData = data.readLong(),
            transport = data.readInt(),
            portNum = data.readInt(),
            vendorId = data.readInt(),
            productId = data.readInt(),
            name = data.readString().orEmpty(),
            node = data.readString().orEmpty(),
            serialId = data.readString().orEmpty(),
        )
    }
}
