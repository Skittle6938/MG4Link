package com.allgo.carplay.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.R
import com.mg4play.carplay.mfi.MfiSelfCheckResult
import com.mg4play.carplay.mfi.Mg4MfiSocketAuthenticator
import java.util.concurrent.Executors

/**
 * Primary CarPlay Activity keeping stock AllGo's exact component name
 * (`com.allgo.carplay.service/.CarPlayActivity`) so the MG4 launcher, `com.allgo.rui`,
 * and `MG4Dash` open MG4Play natively.
 *
 * Binds [CarPlayService], reports foreground/pause/stop lifecycle transitions (`activityChanged`),
 * and runs a background hardware MFi 3.0 diagnostic self-check on startup while waiting for
 * Phase 3's AirPlay/iAP2 projection surface.
 */
class CarPlayActivity : AppCompatActivity() {

    private var serviceBinder: IBinder? = null
    private var serviceBound = false
    private var mfiStatusView: TextView? = null
    private var ruiStatusView: TextView? = null
    @Volatile private var activeProbeAuth: Mg4MfiSocketAuthenticator? = null
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4play-mfi-check").apply { isDaemon = true }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!serviceBound) return
            serviceBinder = service
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                sendActivityChanged(CarPlayService.ACTIVITY_RESUMED)
            }
            updateRuiStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBinder = null
            updateRuiStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val gap = (12 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
        }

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

        root.addView(title)
        root.addView(subtitle)
        root.addView(mfiView)
        root.addView(ruiView)
        setContentView(root)

        updateRuiStatus()
        runMfiSelfCheckAsync()
    }

    override fun onStart() {
        super.onStart()
        if (!serviceBound) {
            serviceBound = runCatching {
                bindService(
                    Intent(this, CarPlayService::class.java),
                    serviceConnection,
                    Context.BIND_AUTO_CREATE,
                )
            }.getOrDefault(false)
        }
    }

    override fun onResume() {
        super.onResume()
        sendActivityChanged(CarPlayService.ACTIVITY_RESUMED)
        updateRuiStatus()
    }

    override fun onPause() {
        sendActivityChanged(CarPlayService.ACTIVITY_PAUSED)
        super.onPause()
    }

    override fun onStop() {
        sendActivityChanged(CarPlayService.ACTIVITY_STOPPED)
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
            serviceBinder = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { activeProbeAuth?.close() }
        activeProbeAuth = null
        probeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun runMfiSelfCheckAsync() {
        runCatching {
            probeExecutor.execute {
                val auth = Mg4MfiSocketAuthenticator()
                activeProbeAuth = auth
                val result = try {
                    auth.selfCheck()
                } finally {
                    auth.close()
                    if (activeProbeAuth === auth) activeProbeAuth = null
                }
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        applyMfiResult(result)
                    }
                }
            }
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
