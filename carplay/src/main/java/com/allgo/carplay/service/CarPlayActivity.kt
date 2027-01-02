package com.allgo.carplay.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
import com.mg4play.carplay.settings.Mg4PlaySettings
import com.mg4play.carplay.ui.CarPlayGestureRecognizer
import com.mg4play.carplay.ui.Mg4PlaySettingsActivity

/**
 * Primary CarPlay Activity keeping stock AllGo's exact component name
 * (`com.allgo.carplay.service/.CarPlayActivity`) so the MG4 launcher, `com.allgo.rui`,
 * and `MG4Dash` open MG4Play natively.
 *
 * Hosts a CarPlay [SurfaceView] with multi-touch forwarding (`TX_DISPATCH_TOUCH`), MG4Link-matching
 * touch gestures (MG4Dash shortcuts pull, 2-finger top / 1-finger side home, 2-finger left-edge
 * quick menu, 2-finger right-edge fullscreen toggle, 3-finger disconnect), and a dark connection /
 * settings overlay when idle.
 */
class CarPlayActivity : AppCompatActivity() {

    private lateinit var settings: Mg4PlaySettings
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureRecognizer = CarPlayGestureRecognizer()

    private var serviceBinder: IBinder? = null
    private var serviceBound = false
    private var currentSurface: Surface? = null
    private var sentSurface: Surface? = null

    private var rootContainer: FrameLayout? = null
    private var surfaceView: SurfaceView? = null
    private var overlayContainer: LinearLayout? = null
    private var mfiStatusView: TextView? = null
    private var ruiStatusView: TextView? = null
    private var sessionStatusView: TextView? = null
    private var networkStatusView: TextView? = null
    private var actionButton: Button? = null
    private var projectionMenu: View? = null

    private var mg4DashPresent = false
    private var mg4DashStripCached = false
    private var mg4DashStripObserverRegistered = false
    private var lastMenuPullMoveMs = 0L
    private var lastImmersiveReported: Boolean? = null
    private var pendingDashConnect = false

    private val mg4DashStripObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            mg4DashStripCached = readMg4DashStripOn()
        }
    }

    private val reportImmersiveRunnable = Runnable {
        if (isDestroyed || isFinishing || !mg4DashPresent) return@Runnable
        val target = surfaceView ?: findViewById<View>(android.R.id.content) ?: return@Runnable
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val immersive = settings.fullscreenMode == Mg4PlaySettings.FullscreenMode.IMMERSIVE && loc[1] <= 0
        runCatching {
            sendBroadcast(
                Intent(CarPlayGestureRecognizer.ACTION_CARPLAY_IMMERSIVE)
                    .setPackage(CarPlayGestureRecognizer.MG4DASH_PACKAGE)
                    .putExtra(CarPlayGestureRecognizer.EXTRA_IMMERSIVE, immersive),
            )
        }
        if (immersive != lastImmersiveReported) {
            lastImmersiveReported = immersive
            Log.i(TAG, "Reported CarPlay immersive=$immersive to MG4Dash")
        }
    }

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
            updateRuiStatus()
            flushPendingDashConnect()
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
            reportImmersiveToMg4Dash()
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
        settings = Mg4PlaySettings(this)
        applyWindowMode()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (projectionMenu != null) {
                        closeProjectionMenu()
                    } else {
                        moveToBackground()
                    }
                }
            },
        )

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val gap = (12 * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        rootContainer = root

        val videoSurface = SurfaceView(this).apply {
            holder.addCallback(surfaceCallback)
            setOnTouchListener { _, event ->
                if (!Mg4PlayController.currentState.videoActive) return@setOnTouchListener false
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

        val overlayBg = ContextCompat.getColor(this, R.color.da_background)
        val textColor = ContextCompat.getColor(this, R.color.da_text)
        val mutedColor = ContextCompat.getColor(this, R.color.da_muted)
        val accentColor = ContextCompat.getColor(this, R.color.da_accent)
        val surfaceColor = ContextCompat.getColor(this, R.color.da_surface)
        val borderColor = ContextCompat.getColor(this, R.color.da_border)

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setBackgroundColor(overlayBg)
            setPadding(pad, pad, pad, pad)
        }
        overlayContainer = overlay

        val title = TextView(this).apply {
            text = getString(R.string.status_ready, BuildConfig.VERSION_NAME)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            gravity = Gravity.CENTER
        }

        val firmware = runCatching { FirmwareInfo.getGeneration().name }.getOrDefault("UNKNOWN")
        val subtitle = TextView(this).apply {
            text = getString(R.string.status_firmware, firmware)
            setTextColor(mutedColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }

        val mfiView = TextView(this).apply {
            text = getString(R.string.status_mfi_checking)
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        mfiStatusView = mfiView

        val ruiView = TextView(this).apply {
            setTextColor(mutedColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        ruiStatusView = ruiView

        val netView = TextView(this).apply {
            setTextColor(mutedColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        networkStatusView = netView

        val sessionView = TextView(this).apply {
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, 0)
        }
        sessionStatusView = sessionView

        fun styledButton(label: String, primary: Boolean, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(if (primary) overlayBg else textColor)
                minWidth = (220 * density).toInt()
                minHeight = (68 * density).toInt()
                setPadding((28 * density).toInt(), (14 * density).toInt(), (28 * density).toInt(), (14 * density).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 22f * density
                    setColor(if (primary) accentColor else surfaceColor)
                    if (!primary) setStroke((1 * density).toInt().coerceAtLeast(1), borderColor)
                }
                setOnClickListener { onClick() }
            }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val connectBtn = styledButton(getString(R.string.action_connect), primary = true) {
            val state = Mg4PlayController.currentState
            if (state.phase == ProjectionCoexistenceContract.PHASE_IDLE) {
                Mg4PlayController.requestUserConnect()
            } else {
                sendStopSession()
            }
        }
        actionButton = connectBtn
        val settingsBtn = styledButton(getString(R.string.mpset_title), primary = false) {
            startActivity(Mg4PlaySettingsActivity.intent(this))
        }
        buttonRow.addView(connectBtn)
        buttonRow.addView(
            settingsBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = (18 * density).toInt()
            },
        )
        val buttonRowParams = LinearLayout.LayoutParams(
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
        overlay.addView(buttonRow, buttonRowParams)

        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
        applyInsetsPolicy(root)

        updateRuiStatus()
        if (savedInstanceState == null) {
            noteDashConnect(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        noteDashConnect(intent)
        flushPendingDashConnect()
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
        mg4DashPresent = readMg4DashPresent()
        mg4DashStripCached = readMg4DashStripOn()
        settings.syncCarPullDownGlobal()
        registerMg4DashStripObserver()
        applyWindowMode()
        rootContainer?.let(::applyInsetsPolicy)
        sendActivityChanged(CarPlayService.ACTIVITY_RESUMED)
        updateRuiStatus()
        renderState(Mg4PlayController.currentState)
        flushPendingDashConnect()
        if (Mg4PlaySettingsActivity.reconnectNeeded) {
            Mg4PlaySettingsActivity.reconnectNeeded = false
            if (Mg4PlayController.currentState.phase != ProjectionCoexistenceContract.PHASE_IDLE) {
                Toast.makeText(this, R.string.mpset_reconnect_notice, Toast.LENGTH_LONG).show()
            }
        }
        reportImmersiveToMg4Dash()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyWindowMode()
            reportImmersiveToMg4Dash()
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(reportImmersiveRunnable)
        gestureRecognizer.reset()
        unregisterMg4DashStripObserver()
        sendActivityChanged(CarPlayService.ACTIVITY_PAUSED)
        super.onPause()
    }

    override fun onStop() {
        closeProjectionMenu()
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

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // While the idle overlay or quick menu is shown, let normal clicks reach their buttons.
        if (projectionMenu != null || !Mg4PlayController.currentState.videoActive) {
            return super.dispatchTouchEvent(ev)
        }

        val usableWidth = surfaceView?.width?.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val sample = CarPlayGestureRecognizer.Sample(
            action = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> CarPlayGestureRecognizer.Action.DOWN
                MotionEvent.ACTION_POINTER_DOWN -> CarPlayGestureRecognizer.Action.POINTER_DOWN
                MotionEvent.ACTION_MOVE -> CarPlayGestureRecognizer.Action.MOVE
                MotionEvent.ACTION_POINTER_UP -> CarPlayGestureRecognizer.Action.POINTER_UP
                MotionEvent.ACTION_UP -> CarPlayGestureRecognizer.Action.UP
                MotionEvent.ACTION_CANCEL -> CarPlayGestureRecognizer.Action.CANCEL
                else -> CarPlayGestureRecognizer.Action.OTHER
            },
            pointerCount = ev.pointerCount,
            x0 = ev.getX(0),
            y0 = ev.getY(0),
            y1 = if (ev.pointerCount > 1) ev.getY(1) else Float.NaN,
            rawX = ev.rawX,
            rawY = ev.rawY,
        )
        val result = gestureRecognizer.onTouch(
            sample,
            CarPlayGestureRecognizer.Env(
                usableWidth = usableWidth,
                density = resources.displayMetrics.density,
                mg4DashStrip = mg4DashStripCached,
                topGestures = !settings.carPullDownOverCarPlay,
            ),
        )
        for (event in result.events) {
            when (event.kind) {
                CarPlayGestureRecognizer.Kind.MENU_PULL_BEGIN -> {
                    cancelCarPlayTouch(ev)
                    Log.i(TAG, "One-finger swipe down from top: MG4Dash shortcuts menu")
                    lastMenuPullMoveMs = SystemClock.elapsedRealtime()
                    sendMenuPull("begin", event.dy)
                }
                CarPlayGestureRecognizer.Kind.MENU_PULL_MOVE -> {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMenuPullMoveMs >= MENU_PULL_THROTTLE_MS) {
                        lastMenuPullMoveMs = now
                        sendMenuPull("move", event.dy)
                    }
                }
                CarPlayGestureRecognizer.Kind.MENU_PULL_END -> sendMenuPull("end", event.dy)
                CarPlayGestureRecognizer.Kind.MENU_PULL_CANCEL -> sendMenuPull("cancel", 0f)
                CarPlayGestureRecognizer.Kind.HOME -> {
                    cancelCarPlayTouch(ev)
                    Log.i(TAG, "Two-finger swipe from top: back to launcher")
                    moveToBackground()
                }
                CarPlayGestureRecognizer.Kind.SIDE_HOME -> {
                    cancelCarPlayTouch(ev)
                    Log.i(TAG, "One-finger swipe in from side: back to launcher")
                    moveToBackground()
                }
                CarPlayGestureRecognizer.Kind.EXIT_DIALOG -> {
                    cancelCarPlayTouch(ev)
                    showProjectionMenu()
                }
                CarPlayGestureRecognizer.Kind.TOGGLE_FULLSCREEN -> {
                    cancelCarPlayTouch(ev)
                    toggleFullscreenFromGesture()
                }
                CarPlayGestureRecognizer.Kind.DISCONNECT -> {
                    cancelCarPlayTouch(ev)
                    Log.i(TAG, "Three-finger swipe down: disconnecting CarPlay")
                    sendStopSession()
                }
            }
        }
        if (result.consumed) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun cancelCarPlayTouch(source: MotionEvent) {
        val cancel = MotionEvent.obtain(source).apply { action = MotionEvent.ACTION_CANCEL }
        try {
            super.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun showProjectionMenu() {
        if (projectionMenu != null) return
        val root = window.decorView as? ViewGroup ?: return
        val menu = layoutInflater.inflate(R.layout.mg4play_projection_menu, root, false)
        menu.setOnClickListener { closeProjectionMenu() }
        menu.findViewById<View>(R.id.menu_disconnect)?.setOnClickListener {
            closeProjectionMenu()
            sendStopSession()
        }
        menu.findViewById<View>(R.id.menu_settings)?.setOnClickListener {
            closeProjectionMenu()
            startActivity(Mg4PlaySettingsActivity.intent(this))
        }
        root.addView(menu)
        projectionMenu = menu
    }

    private fun closeProjectionMenu() {
        val menu = projectionMenu ?: return
        val root = window.decorView as? ViewGroup
        runCatching { root?.removeView(menu) }
        projectionMenu = null
    }

    private fun toggleFullscreenFromGesture() {
        val next = if (settings.fullscreenMode == Mg4PlaySettings.FullscreenMode.IMMERSIVE) {
            Mg4PlaySettings.FullscreenMode.NAV_ONLY
        } else {
            Mg4PlaySettings.FullscreenMode.IMMERSIVE
        }
        settings.fullscreenMode = next
        Log.i(TAG, "Two-finger swipe: full screen $next")
        applyWindowMode()
        rootContainer?.let(::applyInsetsPolicy)
        reportImmersiveToMg4Dash()
    }

    private fun noteDashConnect(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_DASH_CONNECT, false) != true) return
        intent.removeExtra(EXTRA_DASH_CONNECT)
        if (Mg4PlayController.currentState.phase != ProjectionCoexistenceContract.PHASE_IDLE) return
        Log.i(TAG, "MG4Dash asked MG4Play to connect")
        pendingDashConnect = true
    }

    private fun flushPendingDashConnect() {
        if (!pendingDashConnect) return
        if (Mg4PlayController.currentState.phase != ProjectionCoexistenceContract.PHASE_IDLE) {
            pendingDashConnect = false
            return
        }
        val hooks = Mg4PlayController.activeController ?: CarPlayService.controllerHooks ?: return
        pendingDashConnect = false
        hooks.requestConnect(forceYieldAndroidAuto = true)
    }

    private fun moveToBackground() {
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { startActivity(home) }
    }

    @Suppress("DEPRECATION")
    private fun applyWindowMode() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val immersive = settings.fullscreenMode == Mg4PlaySettings.FullscreenMode.IMMERSIVE
        val params = window.attributes
        params.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = params

        WindowCompat.setDecorFitsSystemWindows(window, !immersive)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (immersive) {
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else {
            insetsController.show(WindowInsetsCompat.Type.statusBars())
            insetsController.hide(WindowInsetsCompat.Type.navigationBars())
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun applyInsetsPolicy(root: View) {
        val immersive = settings.fullscreenMode == Mg4PlaySettings.FullscreenMode.IMMERSIVE
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            if (immersive) {
                v.setPadding(0, 0, 0, 0)
                WindowInsetsCompat.CONSUMED
            } else {
                val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
                v.setPadding(0, top, 0, 0)
                insets
            }
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun readMg4DashPresent(): Boolean = runCatching {
        packageManager.getApplicationInfo(CarPlayGestureRecognizer.MG4DASH_PACKAGE, 0).enabled
    }.getOrDefault(false)

    private fun readMg4DashStripOn(): Boolean = mg4DashPresent && runCatching {
        Settings.Global.getInt(
            contentResolver,
            CarPlayGestureRecognizer.GLOBAL_SHORTCUTS_STRIP,
            0,
        ) == 1
    }.getOrDefault(false)

    private fun registerMg4DashStripObserver() {
        if (mg4DashStripObserverRegistered || !mg4DashPresent) return
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(CarPlayGestureRecognizer.GLOBAL_SHORTCUTS_STRIP),
                false,
                mg4DashStripObserver,
            )
            mg4DashStripObserverRegistered = true
        }
    }

    private fun unregisterMg4DashStripObserver() {
        if (!mg4DashStripObserverRegistered) return
        mg4DashStripObserverRegistered = false
        runCatching { contentResolver.unregisterContentObserver(mg4DashStripObserver) }
    }

    private fun sendMenuPull(phase: String, dy: Float) {
        runCatching {
            sendBroadcast(
                Intent(CarPlayGestureRecognizer.ACTION_SHORTCUTS_PULL)
                    .setPackage(CarPlayGestureRecognizer.MG4DASH_PACKAGE)
                    .putExtra(CarPlayGestureRecognizer.EXTRA_PULL_PHASE, phase)
                    .putExtra(CarPlayGestureRecognizer.EXTRA_PULL_DY, dy),
            )
        }.onFailure { err ->
            Log.w(TAG, "MG4Dash menu pull failed: ${err.message}")
        }
    }

    private fun reportImmersiveToMg4Dash() {
        if (!mg4DashPresent) return
        mainHandler.removeCallbacks(reportImmersiveRunnable)
        mainHandler.postDelayed(reportImmersiveRunnable, IMMERSIVE_REPORT_DELAY_MS)
    }

    private fun renderState(state: Mg4PlayUiState) {
        overlayContainer?.visibility = if (state.videoActive) View.GONE else View.VISIBLE
        if (!state.videoActive) closeProjectionMenu()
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

    companion object {
        private const val TAG = "MG4PlayActivity"
        /** Sent by MG4Dash's CarPlay button; MG4Play declares it supports it in its manifest. */
        const val EXTRA_DASH_CONNECT = "mg4dash.connect"
        private const val MENU_PULL_THROTTLE_MS = 20L
        private const val IMMERSIVE_REPORT_DELAY_MS = 120L
    }
}
