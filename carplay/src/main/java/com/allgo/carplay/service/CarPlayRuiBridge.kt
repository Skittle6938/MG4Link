package com.allgo.carplay.service

import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import com.allgo.android.carplay.CarPlayClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Coordinates callbacks between MG4Play (`com.allgo.carplay.service`) and `com.allgo.rui`
 * (`RemoteUIDeviceListener` + `RemoteUISessionHandler`), plus stock launchers and `MG4Dash`.
 *
 * All callback Binder transactions are enqueued **inside** [lock] onto a single-threaded daemon
 * executor (`mg4play-rui-cb`) so delivery order strictly matches state transition order and
 * re-entrant calls from `com.allgo.rui` into `ICarPlayService` never deadlock.
 */
object CarPlayRuiBridge {

    private const val TAG = "MG4PlayRui"

    const val DESCRIPTOR_CONTROL_CB = "com.allgo.carplay.service.IControlClientCallback"
    const val DESCRIPTOR_SESSION_CB = "com.allgo.carplay.service.ISessionStatusCallback"

    // IControlClientCallback transaction codes (verified across all 26 MG4 SWIs)
    const val TX_CLIENT_ADDED = 1
    const val TX_CLIENT_REMOVED = 2
    const val TX_CLIENT_UPDATED = 3

    // ISessionStatusCallback transaction codes (verified across all 26 MG4 SWIs)
    const val TX_SESSION_STARTED = 1
    const val TX_SESSION_FAILED = 2
    const val TX_SESSION_CLOSED = 3
    const val TX_SCREEN_STARTED = 4
    const val TX_SCREEN_STOPPED = 5
    const val TX_PHONE_STATE_UPDATE = 6
    const val TX_PLAYBACK_UPDATE = 7
    const val TX_NATIVE_UI_LAUNCH = 8
    const val TX_TRANSPORT_ID_UPDATE = 14
    const val TX_AUDIO_STOPPED = 16

    /** Stock `CarPlayService` screen-state codes passed as arg 2 of `onSessionStarted`. */
    const val SCREEN_STATE_BACKGROUND = 0
    const val SCREEN_STATE_FOREGROUND = 1

    /**
     * Stock `CarPlayService` / `RemoteUISessionHandler` playback codes:
     * `RemoteUISessionHandler$5.onPlayBackUpdate` computes `mPlaybackState = (state != 5) ? 1 : 0`.
     */
    const val PLAYBACK_STARTED = 3
    const val PLAYBACK_STOPPED = 5

    private val lock = Any()
    private val controlCallbacks = CopyOnWriteArrayList<IBinder>()
    private val sessionCallbacks = CopyOnWriteArrayList<IBinder>()
    private val errorCallbacks = CopyOnWriteArrayList<IBinder>()
    private val deathRecipients = HashMap<IBinder, IBinder.DeathRecipient>()

    @Volatile
    private var activeClient: CarPlayClient? = null

    @Volatile
    private var screenShown = false

    @Volatile
    private var playbackActive = false

    @Volatile
    private var phoneCallActive = false

    private val defaultExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4play-rui-cb").apply { isDaemon = true }
    }

    @Volatile
    private var callbackExecutor: ExecutorService = defaultExecutor

    internal fun setExecutorForTests(executor: ExecutorService) {
        callbackExecutor = executor
    }

    internal fun restoreDefaultExecutorForTests() {
        callbackExecutor = defaultExecutor
    }

    fun isSessionActive(): Boolean = activeClient != null

    fun activeControlClient(): CarPlayClient? = activeClient

    fun registeredCallbackCounts(): Pair<Int, Int> = synchronized(lock) {
        pruneDeadBindersLocked()
        controlCallbacks.size to sessionCallbacks.size
    }

    fun register(controlCb: IBinder?, sessionCb: IBinder?, errorCb: IBinder?) {
        val controlAdded: Boolean
        val sessionAdded: Boolean
        val activeNow: Boolean
        synchronized(lock) {
            pruneDeadBindersLocked()
            controlAdded = addCallbackLocked(controlCb, controlCallbacks)
            sessionAdded = addCallbackLocked(sessionCb, sessionCallbacks)
            addCallbackLocked(errorCb, errorCallbacks)

            val replayClient = activeClient
            val replayScreen = screenShown
            activeNow = replayClient != null
            if (replayClient != null) {
                val screenState = if (replayScreen) SCREEN_STATE_FOREGROUND else SCREEN_STATE_BACKGROUND
                dispatchLocked {
                    if (controlAdded && controlCb != null) {
                        sendClientCallback(controlCb, TX_CLIENT_ADDED, replayClient)
                    }
                    if (sessionAdded && sessionCb != null) {
                        sendSessionStarted(sessionCb, replayClient, screenState)
                        if (replayScreen) sendEmptySessionCallback(sessionCb, TX_SCREEN_STARTED)
                    }
                }
            }
        }
        Log.i(
            TAG,
            "register control=${controlCb != null} session=${sessionCb != null} " +
                "error=${errorCb != null} active=$activeNow",
        )
    }

    fun unregister(controlCb: IBinder?, sessionCb: IBinder?, errorCb: IBinder?) {
        synchronized(lock) {
            if (controlCb != null) {
                controlCallbacks.remove(controlCb)
                unlinkIfUnusedLocked(controlCb)
            }
            if (sessionCb != null) {
                sessionCallbacks.remove(sessionCb)
                unlinkIfUnusedLocked(sessionCb)
            }
            if (errorCb != null) {
                errorCallbacks.remove(errorCb)
                unlinkIfUnusedLocked(errorCb)
            }
        }
    }

    /**
     * Announces a newly active CarPlay session to `com.allgo.rui` (lights up launcher & MG4Dash).
     * Always reports `TRANSPORTMODE_USB (1)` because stock `RemoteUIDeviceListener$3.onControlClientAdded`
     * gates `DEVICE_ADDED` dispatch strictly on `getTransport() == 1` (just like MG4Link's `RelayState`).
     */
    fun startSession(
        phoneName: String = CarPlayClient.DEFAULT_NAME,
        bluetoothMac: ByteArray? = null,
        wireless: Boolean = true,
    ) {
        val btMac = bluetoothMac?.takeIf { it.size == CarPlayClient.MAC_LENGTH }
            ?: CarPlayClient.defaultBtMac()
        val client = CarPlayClient(
            mNativeHandle = 1L,
            mStatus = CarPlayClient.STATUS_SESSION_STARTED,
            mInfoMask = CarPlayClient.DEFAULT_INFO_MASK,
            mClientID = CarPlayClient.DEFAULT_CLIENT_ID,
            mType = CarPlayClient.TRANSPORTMODE_USB,
            bluetoothMac = btMac,
            mName = phoneName.ifBlank { CarPlayClient.DEFAULT_NAME },
        )
        val controlCount: Int
        val sessionCount: Int
        synchronized(lock) {
            pruneDeadBindersLocked()
            // Cleanly close any prior active session before announcing a replacement client.
            if (activeClient != null) {
                endSessionLocked()
            }
            activeClient = client
            playbackActive = false
            phoneCallActive = false
            val showScreen = screenShown
            val screenState = if (showScreen) SCREEN_STATE_FOREGROUND else SCREEN_STATE_BACKGROUND
            val controls = controlCallbacks.toList()
            val sessions = sessionCallbacks.toList()
            controlCount = controls.size
            sessionCount = sessions.size
            dispatchLocked {
                controls.forEach { sendClientCallback(it, TX_CLIENT_ADDED, client) }
                sessions.forEach {
                    sendSessionStarted(it, client, screenState)
                    if (showScreen) sendEmptySessionCallback(it, TX_SCREEN_STARTED)
                }
            }
        }
        // Never log phoneName (often contains owner's personal name).
        Log.i(TAG, "CarPlay session started (wireless=$wireless, ruiControl=$controlCount, ruiSession=$sessionCount)")
    }

    /** Announces that the CarPlay session has ended cleanly. */
    fun endSession() {
        val ended: Boolean
        synchronized(lock) {
            ended = endSessionLocked()
        }
        if (ended) Log.i(TAG, "CarPlay session ended")
    }

    /** Re-announces `onSessionStarted` when `com.allgo.rui` explicitly calls `ICarPlayService.startSession`. */
    fun onRuiSessionRequested() {
        synchronized(lock) {
            val client = activeClient ?: return
            val showScreen = screenShown
            val screenState = if (showScreen) SCREEN_STATE_FOREGROUND else SCREEN_STATE_BACKGROUND
            val sessions = sessionCallbacks.toList()
            dispatchLocked {
                sessions.forEach {
                    sendSessionStarted(it, client, screenState)
                    if (showScreen) sendEmptySessionCallback(it, TX_SCREEN_STARTED)
                }
            }
        }
    }

    fun setScreenShown(shown: Boolean) {
        synchronized(lock) {
            if (screenShown == shown) return
            screenShown = shown
            if (activeClient == null) return
            val sessions = sessionCallbacks.toList()
            val tx = if (shown) TX_SCREEN_STARTED else TX_SCREEN_STOPPED
            dispatchLocked { sessions.forEach { sendEmptySessionCallback(it, tx) } }
        }
    }

    fun setPlaybackActive(playing: Boolean) {
        synchronized(lock) {
            if (playbackActive == playing) return
            playbackActive = playing
            if (activeClient == null) return
            val sessions = sessionCallbacks.toList()
            val state = if (playing) PLAYBACK_STARTED else PLAYBACK_STOPPED
            dispatchLocked { sessions.forEach { sendIntSessionCallback(it, TX_PLAYBACK_UPDATE, state) } }
        }
    }

    fun setPhoneCallActive(inCall: Boolean) {
        synchronized(lock) {
            if (phoneCallActive == inCall) return
            phoneCallActive = inCall
            if (activeClient == null) return
            val sessions = sessionCallbacks.toList()
            val state = if (inCall) 1 else 0
            dispatchLocked { sessions.forEach { sendIntSessionCallback(it, TX_PHONE_STATE_UPDATE, state) } }
        }
    }

    fun notifyNativeUiLaunch(code: Int = 1) {
        synchronized(lock) {
            val sessions = sessionCallbacks.toList()
            dispatchLocked { sessions.forEach { sendIntSessionCallback(it, TX_NATIVE_UI_LAUNCH, code) } }
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            for ((binder, recipient) in deathRecipients) {
                runCatching { binder.unlinkToDeath(recipient, 0) }
            }
            deathRecipients.clear()
            controlCallbacks.clear()
            sessionCallbacks.clear()
            errorCallbacks.clear()
            activeClient = null
            screenShown = false
            playbackActive = false
            phoneCallActive = false
        }
    }

    private fun endSessionLocked(): Boolean {
        val previous = activeClient ?: return false
        activeClient = null
        val wasScreen = screenShown
        playbackActive = false
        phoneCallActive = false
        val controls = controlCallbacks.toList()
        val sessions = sessionCallbacks.toList()
        val closedClient = previous.withStatus(CarPlayClient.STATUS_DISCONNECTED)
        dispatchLocked {
            sessions.forEach {
                if (wasScreen) sendEmptySessionCallback(it, TX_SCREEN_STOPPED)
                sendSessionClosed(it, closedClient)
            }
            controls.forEach { sendClientCallback(it, TX_CLIENT_REMOVED, closedClient) }
        }
        return true
    }

    private fun addCallbackLocked(binder: IBinder?, list: CopyOnWriteArrayList<IBinder>): Boolean {
        if (binder == null || !binder.isBinderAlive) return false
        if (!linkDeathLocked(binder)) return false
        if (!list.contains(binder)) list.add(binder)
        return true
    }

    private fun linkDeathLocked(binder: IBinder): Boolean {
        if (deathRecipients.containsKey(binder)) return true
        val recipient = IBinder.DeathRecipient { removeDeadBinder(binder) }
        return try {
            binder.linkToDeath(recipient, 0)
            deathRecipients[binder] = recipient
            true
        } catch (_: DeadObjectException) {
            removeDeadBinderLocked(binder)
            false
        } catch (_: Exception) {
            // Local in-process binders (e.g. unit tests) may not support linkToDeath; keep if alive.
            binder.isBinderAlive
        }
    }

    private fun removeDeadBinder(binder: IBinder) {
        synchronized(lock) { removeDeadBinderLocked(binder) }
    }

    private fun removeDeadBinderLocked(binder: IBinder) {
        controlCallbacks.remove(binder)
        sessionCallbacks.remove(binder)
        errorCallbacks.remove(binder)
        deathRecipients.remove(binder)?.let { runCatching { binder.unlinkToDeath(it, 0) } }
    }

    private fun unlinkIfUnusedLocked(binder: IBinder) {
        if (controlCallbacks.contains(binder) ||
            sessionCallbacks.contains(binder) ||
            errorCallbacks.contains(binder)
        ) {
            return
        }
        deathRecipients.remove(binder)?.let { runCatching { binder.unlinkToDeath(it, 0) } }
    }

    private fun pruneDeadBindersLocked() {
        val dead = (controlCallbacks + sessionCallbacks + errorCallbacks).filter { !it.isBinderAlive }
        for (binder in dead) {
            removeDeadBinderLocked(binder)
        }
    }

    private fun dispatchLocked(block: () -> Unit) {
        runCatching { callbackExecutor.execute(block) }
    }

    private fun sendClientCallback(cb: IBinder, txCode: Int, client: CarPlayClient) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_CONTROL_CB)
            data.writeInt(1)
            client.writeToParcel(data, 0)
            cb.transact(txCode, data, reply, 0)
            reply.readException()
        } catch (_: DeadObjectException) {
            removeDeadBinder(cb)
        } catch (e: Exception) {
            Log.w(TAG, "IControlClientCallback#$txCode failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendSessionStarted(cb: IBinder, client: CarPlayClient, screenState: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SESSION_CB)
            data.writeInt(1)
            client.writeToParcel(data, 0)
            data.writeInt(screenState)
            cb.transact(TX_SESSION_STARTED, data, reply, 0)
            reply.readException()
        } catch (_: DeadObjectException) {
            removeDeadBinder(cb)
        } catch (e: Exception) {
            Log.w(TAG, "ISessionStatusCallback#onSessionStarted failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendSessionClosed(cb: IBinder, client: CarPlayClient) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SESSION_CB)
            data.writeInt(1)
            client.writeToParcel(data, 0)
            cb.transact(TX_SESSION_CLOSED, data, reply, 0)
            reply.readException()
        } catch (_: DeadObjectException) {
            removeDeadBinder(cb)
        } catch (e: Exception) {
            Log.w(TAG, "ISessionStatusCallback#onSessionClosed failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendEmptySessionCallback(cb: IBinder, txCode: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SESSION_CB)
            cb.transact(txCode, data, reply, 0)
            reply.readException()
        } catch (_: DeadObjectException) {
            removeDeadBinder(cb)
        } catch (e: Exception) {
            Log.w(TAG, "ISessionStatusCallback#$txCode failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendIntSessionCallback(cb: IBinder, txCode: Int, value: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_SESSION_CB)
            data.writeInt(value)
            cb.transact(txCode, data, reply, 0)
            reply.readException()
        } catch (_: DeadObjectException) {
            removeDeadBinder(cb)
        } catch (e: Exception) {
            Log.w(TAG, "ISessionStatusCallback#$txCode($value) failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
