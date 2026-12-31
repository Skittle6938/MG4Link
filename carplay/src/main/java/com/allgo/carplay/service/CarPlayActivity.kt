package com.allgo.carplay.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.R
import com.mg4play.carplay.mfi.MfiSelfCheckResult
import com.mg4play.carplay.session.Mg4PlayController
import com.mg4play.carplay.session.Mg4PlayUiState

/**
 * Primary CarPlay Activity keeping stock AllGo's exact component name
 * (`com.allgo.carplay.service/.CarPlayActivity`) so the MG4 launcher, `com.allgo.rui`,
 * and `MG4Dash` open MG4Play natively.
 *
 * Hosts a full-screen CarPlay [SurfaceView] with multi-touch forwarding (`TX_DISPATCH_TOUCH`)
 * beneath a dark connection/diagnostic overlay that automatically hides on the first rendered
 * video frame and reappears when CarPlay disconnects.
 */
class CarPlayActivity : AppCompatActivity() {

    private var serviceBinder: IBinder? = null
    private var serviceBound = false
    private var currentSurface: Surface? = null
    private var sentSurface: Surface? = null
    private var pendingUsbAttach = false

    private var surfaceView: SurfaceView? = null
    private var overlayContainer: LinearLayout? = null
    private var mfiStatusView: TextView? = null
    private var ruiStatusView: TextView? = null
    private var sessionStatusView: TextView? = null
    private var networkStatusView: TextView? = null
    private var actionButton: Button? = null

    private val stateListener: (Mg4PlayUiState) -> Unit = { state ->
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                renderState(state)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!serviceBound) return
            serviceBinder = service
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                sendActivityChanged(CarPlayService.ACTIVITY_RESUMED)
            }
            val surf = currentSurface?.takeIf { it.isValid }
            val sv = surfaceView
            if (sv != null && sv.width > 0 && sv.height > 0) {
                Mg4PlayController.updateSurfaceSize(sv.width, sv.height)
            }
            if (surf != null && surf !== sentSurface) {
                sentSurface = surf
                sendSetSurface(surf)
            }
            if (pendingUsbAttach) {
                pendingUsbAttach = false
                Mg4PlayController.notifyUsbDeviceAttached()
            }
            updateRuiStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBinder = null
            sentSurface = null
            updateRuiStatus()
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            currentSurface = holder.surface
            if (serviceBinder != null && holder.surface !== sentSurface) {
                sentSurface = holder.surface
                sendSetSurface(holder.surface)
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            currentSurface = holder.surface
            Mg4PlayController.updateSurfaceSize(width, height)
            if (serviceBinder != null && holder.surface !== sentSurface) {
                sentSurface = holder.surface
                sendSetSurface(holder.surface)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            currentSurface = null
            sentSurface = null
            sendSetSurface(null)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveFullscreen()

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val gap = (12 * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val videoSurface = SurfaceView(this).apply {
            holder.addCallback(surfaceCallback)
            setOnTouchListener { _, event ->
                dispatchTouchToService(event)
                true
            }
        }
        surfaceView = videoSurface
        root.addView(
            videoSurface,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE6000000.toInt())
            setPadding(pad, pad, pad, pad)
        }
        overlayContainer = overlay

        val title = TextView(this).apply {
            text = getString(R.string.status_ready, BuildConfig.VERSION_NAME)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
        }

        val firmware = runCatching { FirmwareInfo.getGeneration().name }.getOrDefault("UNKNOWN")
        val subtitle = TextView(this).apply {
            text = getString(R.string.status_firmware, firmware)
            setTextColor(0xFF9CA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }

        val mfiView = TextView(this).apply {
            text = getString(R.string.status_mfi_checking)
            setTextColor(0xFF93C5FD.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        mfiStatusView = mfiView

        val ruiView = TextView(this).apply {
            setTextColor(0xFF9CA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        ruiStatusView = ruiView

        val netView = TextView(this).apply {
            setTextColor(0xFF9CA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        networkStatusView = netView

        val sessionView = TextView(this).apply {
            setTextColor(0xFFE5E7EB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        sessionStatusView = sessionView

        val button = Button(this).apply {
            text = getString(R.string.action_connect)
            setOnClickListener {
                val state = Mg4PlayController.currentState
                if (state.phase == ProjectionCoexistenceContract.PHASE_IDLE) {
                    Mg4PlayController.requestUserConnect()
                } else {
                    sendStopSession()
                }
            }
        }
        actionButton = button
        val buttonParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = gap * 2
        }

        overlay.addView(title)
        overlay.addView(subtitle)
        overlay.addView(mfiView)
        overlay.addView(ruiView)
        overlay.addView(netView)
        overlay.addView(sessionView)
        overlay.addView(button, buttonParams)

        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, _ ->
            v.setPadding(0, 0, 0, 0)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)

        handleUsbAttachIntent(intent)
        updateRuiStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbAttachIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        Mg4PlayController.addStateListener(stateListener)
        val serviceIntent = Intent(this, CarPlayService::class.java)
        runCatching { startService(serviceIntent) }
        if (!serviceBound) {
            serviceBound = runCatching {
                bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        sendActivityChanged(CarPlayService.ACTIVITY_RESUMED)
        updateRuiStatus()
        renderState(Mg4PlayController.currentState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val params = window.attributes
        params.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = params

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onPause() {
        sendActivityChanged(CarPlayService.ACTIVITY_PAUSED)
        super.onPause()
    }

    override fun onStop() {
        Mg4PlayController.removeStateListener(stateListener)
        // Always clear the Surface BEFORE unbinding so MediaCodec never retains a destroyed Surface.
        sentSurface = null
        sendSetSurface(null)
        sendActivityChanged(CarPlayService.ACTIVITY_STOPPED)
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
            serviceBinder = null
        }
        super.onStop()
    }

    private fun handleUsbAttachIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (Mg4PlayController.activeController != null) {
            Mg4PlayController.notifyUsbDeviceAttached()
        } else {
            pendingUsbAttach = true
        }
    }

    private fun renderState(state: Mg4PlayUiState) {
        overlayContainer?.visibility = if (state.videoActive) View.GONE else View.VISIBLE
        state.mfiResult?.let(::applyMfiResult)
        updateRuiStatus()

        networkStatusView?.text = if (state.networkSummary.isNotBlank()) {
            getString(R.string.status_network, state.airPlayPort, state.networkSummary)
        } else {
            getString(R.string.status_network_waiting, state.airPlayPort)
        }

        sessionStatusView?.text = when (state.phase) {
            ProjectionCoexistenceContract.PHASE_CONNECTED -> getString(R.string.status_connected)
            ProjectionCoexistenceContract.PHASE_CONNECTING -> getString(R.string.status_connecting)
            else -> if (state.androidAutoActive) {
                getString(R.string.status_aa_active)
            } else {
                getString(R.string.status_waiting_iphone)
            }
        }

        actionButton?.text = if (state.phase == ProjectionCoexistenceContract.PHASE_IDLE) {
            getString(R.string.action_connect)
        } else {
            getString(R.string.action_disconnect)
        }
    }

    private fun applyMfiResult(result: MfiSelfCheckResult) {
        val view = mfiStatusView ?: return
        if (result.ok) {
            view.setTextColor(0xFF4ADE80.toInt())
            view.text = getString(
                R.string.status_mfi_ok,
                result.chipDescription,
                result.certificateBytes,
                result.signLatencyMs,
            )
        } else {
            view.setTextColor(0xFFFBBF24.toInt())
            view.text = getString(R.string.status_mfi_unavailable, result.error ?: "unavailable")
        }
    }

    private fun updateRuiStatus() {
        val (controls, sessions) = CarPlayRuiBridge.registeredCallbackCounts()
        ruiStatusView?.text = getString(R.string.status_rui_bridge, controls, sessions)
    }

    private fun sendSetSurface(surface: Surface?) {
        val binder = serviceBinder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            if (surface != null && surface.isValid) {
                data.writeInt(1)
                surface.writeToParcel(data, 0)
            } else {
                data.writeInt(0)
            }
            binder.transact(CarPlayService.TX_SET_SURFACE, data, reply, 0)
            reply.readException()
        } catch (_: Exception) {
            // Service unbound concurrently.
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun dispatchTouchToService(event: MotionEvent) {
        val binder = serviceBinder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            data.writeInt(1)
            event.writeToParcel(data, 0)
            binder.transact(CarPlayService.TX_DISPATCH_TOUCH, data, reply, 0)
            reply.readException()
        } catch (_: Exception) {
            // Service unbound concurrently.
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendStopSession() {
        val binder = serviceBinder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            binder.transact(CarPlayService.TX_STOP_SESSION, data, reply, 0)
            reply.readException()
        } catch (_: Exception) {
            // Service unbound concurrently.
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendActivityChanged(state: Int) {
        val binder = serviceBinder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayService.DESCRIPTOR)
            data.writeInt(state)
            binder.transact(CarPlayService.TX_ACTIVITY_CHANGED, data, reply, 0)
            reply.readException()
        } catch (_: Exception) {
            // Service unbound concurrently.
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
