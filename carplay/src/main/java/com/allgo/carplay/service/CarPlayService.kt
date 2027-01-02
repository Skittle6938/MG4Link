package com.allgo.carplay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.allgo.android.carplay.CarPlayClient
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.mg4play.carplay.AllgoCarPlayMediaBridge
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.Mg4PlaySessionState
import com.mg4play.carplay.R
import com.mg4play.carplay.hud.CarPlayClusterYield
import com.mg4play.carplay.mfi.Mg4MfiSocketAuthenticator
import com.mg4play.carplay.session.Mg4PlayController

/**
 * CarPlay system service implementing stock AllGo's exact `com.allgo.carplay.service.ICarPlayService`
 * 22-transaction Binder contract (verified identical across all 26 MG4 firmwares).
 *
 * Callers are restricted to system UIDs (`< FIRST_APPLICATION_UID`), platform-signed packages
 * (`com.allgo.rui`, stock SAIC launchers, `MG4Link`), and `app.mg4dash`.
 */
class CarPlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var mediaBridge: AllgoCarPlayMediaBridge? = null
    @Volatile private var mfiAuthenticator: Mg4MfiSocketAuthenticator? = null
    @Volatile private var ownedController: Mg4PlayController? = null
    @Volatile private var destroyed = false
    private val serviceLock = Any()

    @Volatile private var userChoice: Int = 1
    @Volatile private var nightMode: Boolean = false
    @Volatile private var touchDisabled: Boolean = false
    @Volatile private var clusterYieldRegistered: Boolean = false

    override fun onCreate() {
        super.onCreate()
        registerClusterYieldReceiver()
        var controllerToStart: Mg4PlayController? = null
        synchronized(serviceLock) {
            destroyed = false
            mediaBridge = AllgoCarPlayMediaBridge(this)
            mfiAuthenticator = Mg4MfiSocketAuthenticator()
            if (autoStartController && controllerHooks == null) {
                val controller = Mg4PlayController(
                    context = this,
                    mfiProvider = ::mfi,
                    mediaBridgeProvider = ::mediaCard,
                    openActivity = ::openCarPlayActivity,
                )
                ownedController = controller
                controllerHooks = controller
                controllerToStart = controller
            }
        }
        controllerToStart?.start()
        Mg4PlaySessionState.onUserDisconnectRequested = { silentYield -> handleStopSession(silentYield) }
    }

    override fun onBind(intent: Intent?): IBinder = carPlayBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true) {
            // Boot FGS uses CONNECTED_DEVICE only (Android 15+ forbids MEDIA_PLAYBACK from BOOT_COMPLETED).
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterClusterYieldReceiver()
        Mg4PlaySessionState.onUserDisconnectRequested = null
        handleStopSession()
        val controller: Mg4PlayController?
        val bridge: AllgoCarPlayMediaBridge?
        val mfi: Mg4MfiSocketAuthenticator?
        synchronized(serviceLock) {
            destroyed = true
            controller = ownedController
            ownedController = null
            if (controller != null && controllerHooks === controller) {
                controllerHooks = null
            }
            bridge = mediaBridge
            mediaBridge = null
            mfi = mfiAuthenticator
            mfiAuthenticator = null
        }
        runCatching { controller?.stop() }
        bridge?.close()
        // Non-blocking close unblocks any in-flight MFISocket read without stalling the main thread.
        runCatching { mfi?.close() }
        super.onDestroy()
    }

    fun mfi(): Mg4MfiSocketAuthenticator? = synchronized(serviceLock) {
        if (destroyed) return null
        mfiAuthenticator ?: Mg4MfiSocketAuthenticator().also { mfiAuthenticator = it }
    }

    fun mediaCard(): AllgoCarPlayMediaBridge? = mediaBridge

    private fun registerClusterYieldReceiver() {
        if (clusterYieldRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                CarPlayClusterYield.receiver,
                CarPlayClusterYield.intentFilter(),
                ContextCompat.RECEIVER_EXPORTED,
            )
            clusterYieldRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "Failed to register CarPlayClusterYield receiver: ${err.message}")
        }
    }

    private fun unregisterClusterYieldReceiver() {
        if (!clusterYieldRegistered) return
        clusterYieldRegistered = false
        runCatching { unregisterReceiver(CarPlayClusterYield.receiver) }
    }

    private fun handleStopSession(silentYield: Boolean = false) {
        controllerHooks?.onStopSession(silentYield)
        mediaBridge?.sessionEnded()
        CarPlayRuiBridge.endSession()
        Mg4PlaySessionState.publish(this, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
    }

    private fun openCarPlayActivity() {
        mainHandler.post {
            runCatching {
                startActivity(
                    Intent(this, CarPlayActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION,
                        )
                    },
                )
            }.onFailure { err ->
                Log.w(TAG, "Failed to launch CarPlayActivity: ${err.message}")
            }
        }
    }

    private fun callerAllowed(uid: Int): Boolean {
        callerAllowedOverride?.let { return it(uid) }
        if (uid < Process.FIRST_APPLICATION_UID || uid == Process.myUid()) return true
        val pm = packageManager ?: return false
        return try {
            if (pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH) {
                true
            } else {
                pm.getPackagesForUid(uid)?.any { it in ALLOWED_EXTERNAL_PACKAGES } == true
            }
        } catch (e: Exception) {
            Log.w(TAG, "callerAllowed($uid) check failed: ${e.message}")
            false
        }
    }

    private val carPlayBinder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESCRIPTOR)
                return true
            }
            if (code !in TX_REGISTER..TX_UNREGISTER) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(DESCRIPTOR)
            val callingUid = getCallingUid()
            if (!callerAllowed(callingUid)) {
                Log.w(TAG, "ICarPlayService tx=$code refused for uid=$callingUid")
                reply?.writeException(SecurityException("Caller uid=$callingUid is not authorized for ICarPlayService"))
                return true
            }
            return handleTransaction(code, data, reply)
        }
    }

    private fun handleTransaction(code: Int, data: Parcel, reply: Parcel?): Boolean {
        when (code) {
            TX_REGISTER -> {
                val controlCb = data.readStrongBinder()
                val sessionCb = data.readStrongBinder()
                val errorCb = data.readStrongBinder()
                CarPlayRuiBridge.register(controlCb, sessionCb, errorCb)
                reply?.writeNoException()
                return true
            }
            TX_SET_SURFACE -> {
                val surface = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                val hooks = controllerHooks
                if (hooks != null) {
                    hooks.onSurfaceChanged(surface)
                } else {
                    surface?.release()
                }
                reply?.writeNoException()
                return true
            }
            TX_DISPATCH_TOUCH -> {
                val event = if (data.readInt() != 0) MotionEvent.CREATOR.createFromParcel(data) else null
                val result = try {
                    if (event != null && !touchDisabled) controllerHooks?.onTouchEvent(event) ?: 0 else 0
                } finally {
                    event?.recycle()
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                return true
            }
            TX_DISPATCH_KEY -> {
                val keyCode = data.readInt()
                val action = data.readInt()
                val result = controllerHooks?.onKeyEvent(keyCode, action) ?: -1
                reply?.writeNoException()
                reply?.writeInt(result)
                return true
            }
            TX_START_SESSION -> {
                if (data.readInt() != 0) CarPlayClient.CREATOR.createFromParcel(data)
                data.readInt() // lastScreenMode
                data.readInt() // lastAudioMode
                CarPlayRuiBridge.onRuiSessionRequested()
                controllerHooks?.requestConnect(forceYieldAndroidAuto = true)
                openCarPlayActivity()
                reply?.writeNoException()
                return true
            }
            TX_PAUSE_CARPLAY -> {
                val pause = data.readInt() != 0
                controllerHooks?.onPauseCarPlay(pause)
                if (pause) CarPlayRuiBridge.setScreenShown(false)
                reply?.writeNoException()
                return true
            }
            TX_RESUME_CARPLAY -> {
                controllerHooks?.onResumeCarPlay()
                openCarPlayActivity()
                reply?.writeNoException()
                return true
            }
            TX_STOP_SESSION -> {
                handleStopSession()
                reply?.writeNoException()
                return true
            }
            TX_GET_ACTIVE_CLIENT -> {
                if (reply != null) {
                    reply.writeNoException()
                    val client = CarPlayRuiBridge.activeControlClient()
                    if (client != null) {
                        reply.writeInt(1)
                        client.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                    } else {
                        reply.writeInt(0)
                    }
                }
                return true
            }
            TX_ACTIVITY_CHANGED -> {
                val state = data.readInt()
                CarPlayRuiBridge.setScreenShown(state == ACTIVITY_RESUMED)
                reply?.writeNoException()
                return true
            }
            TX_SCREEN_FOCUS_CHANGED -> {
                val focus = data.readInt()
                controllerHooks?.onScreenFocusChanged(focus)
                reply?.writeNoException()
                return true
            }
            TX_LAUNCH_SIRI -> {
                val mode = data.readInt()
                val result = if (CarPlayRuiBridge.isSessionActive()) {
                    controllerHooks?.onLaunchSiri(mode) ?: -1
                } else {
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                return true
            }
            TX_LAUNCH_APP -> {
                val appId = data.readInt()
                openCarPlayActivity()
                val result = controllerHooks?.onLaunchApp(appId) ?: 0
                reply?.writeNoException()
                reply?.writeInt(result)
                return true
            }
            TX_DIAL -> {
                val number = data.readString()
                val result = if (CarPlayRuiBridge.isSessionActive() && !number.isNullOrBlank()) {
                    controllerHooks?.onDial(number) ?: -1
                } else {
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                return true
            }
            TX_GET_CLIENT_LIST -> {
                if (reply != null) {
                    val list = ArrayList<CarPlayClient>()
                    CarPlayRuiBridge.activeControlClient()?.let { list.add(it) }
                    val bundle = Bundle().apply {
                        putParcelableArrayList(BUNDLE_KEY_CLIENT_LIST, list)
                    }
                    reply.writeNoException()
                    reply.writeInt(1)
                    bundle.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                return true
            }
            TX_IS_SESSION_ACTIVE -> {
                reply?.writeNoException()
                reply?.writeInt(if (CarPlayRuiBridge.isSessionActive()) 1 else 0)
                return true
            }
            TX_DISABLE_TOUCH -> {
                touchDisabled = data.readInt() != 0
                controllerHooks?.onDisableTouchInput(touchDisabled)
                reply?.writeNoException()
                return true
            }
            TX_SET_USER_CHOICE -> {
                userChoice = data.readInt()
                reply?.writeNoException()
                return true
            }
            TX_GET_PLUGIN_VERSION -> {
                reply?.writeNoException()
                reply?.writeString("mg4play-${BuildConfig.VERSION_NAME}")
                return true
            }
            TX_SET_NIGHT_MODE -> {
                nightMode = data.readInt() != 0
                controllerHooks?.onNightModeChanged(nightMode)
                reply?.writeNoException()
                return true
            }
            TX_GET_SIRI_STATUS -> {
                val status = controllerHooks?.siriStatus() ?: 0
                reply?.writeNoException()
                reply?.writeInt(status)
                return true
            }
            TX_UNREGISTER -> {
                val controlCb = data.readStrongBinder()
                val sessionCb = data.readStrongBinder()
                val errorCb = data.readStrongBinder()
                CarPlayRuiBridge.unregister(controlCb, sessionCb, errorCb)
                reply?.writeNoException()
                return true
            }
            else -> return false
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_running))
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "MG4PlayService"
        const val DESCRIPTOR = "com.allgo.carplay.service.ICarPlayService"
        const val EXTRA_FOREGROUND = "mg4play_foreground"
        const val BUNDLE_KEY_CLIENT_LIST = "ClientList"

        const val ACTIVITY_STOPPED = 1
        const val ACTIVITY_PAUSED = 2
        const val ACTIVITY_RESUMED = 3

        const val APP_HOME = 0
        const val APP_MUSIC = 1
        const val APP_MAPS = 2
        const val APP_PHONE = 3
        const val APP_NOW_PLAYING = 4

        const val SIRI_PREWARM = 1
        const val SIRI_BUTTON_DOWN = 2
        const val SIRI_BUTTON_UP = 3

        /** Stock `RemoteUISessionHandler.getVoiceAssistanceStatus`: `3` = Siri active, `0` = idle. */
        const val SIRI_STATUS_IDLE = 0
        const val SIRI_STATUS_ACTIVE = 3

        const val TX_REGISTER = 1
        const val TX_SET_SURFACE = 2
        const val TX_DISPATCH_TOUCH = 3
        const val TX_DISPATCH_KEY = 4
        const val TX_START_SESSION = 5
        const val TX_PAUSE_CARPLAY = 6
        const val TX_RESUME_CARPLAY = 7
        const val TX_STOP_SESSION = 8
        const val TX_GET_ACTIVE_CLIENT = 9
        const val TX_ACTIVITY_CHANGED = 10
        const val TX_SCREEN_FOCUS_CHANGED = 11
        const val TX_LAUNCH_SIRI = 12
        const val TX_LAUNCH_APP = 13
        const val TX_DIAL = 14
        const val TX_GET_CLIENT_LIST = 15
        const val TX_IS_SESSION_ACTIVE = 16
        const val TX_DISABLE_TOUCH = 17
        const val TX_SET_USER_CHOICE = 18
        const val TX_GET_PLUGIN_VERSION = 19
        const val TX_SET_NIGHT_MODE = 20
        const val TX_GET_SIRI_STATUS = 21
        const val TX_UNREGISTER = 22

        private const val CHANNEL_ID = "mg4play_service"
        private const val NOTIFICATION_ID = 4101
        private val ALLOWED_EXTERNAL_PACKAGES = setOf("app.mg4dash")

        /** Active Phase 3 protocol controller hooks; instantiated automatically in [onCreate]. */
        @Volatile
        var controllerHooks: CarPlayControllerHooks? = null

        /** Unit-test switch preventing parallel Robolectric tests from competing for TCP port 7001. */
        @Volatile
        internal var autoStartController: Boolean = true

        /** Unit-test hook for verifying caller UID authorization paths. */
        @Volatile
        internal var callerAllowedOverride: ((Int) -> Boolean)? = null
    }
}
