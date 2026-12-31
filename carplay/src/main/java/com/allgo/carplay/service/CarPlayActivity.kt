package com.allgo.carplay.service

import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.R

/**
 * Primary CarPlay Activity keeping stock AllGo's exact component name
 * (`com.allgo.carplay.service/.CarPlayActivity`) so the MG4 launcher, `com.allgo.rui`,
 * and MG4Dash open MG4Play natively.
 *
 * Phase 1 renders a minimal diagnostic status view; Phase 2/3 binds [CarPlayService] and
 * hosts the CarPlay video surface and touch input.
 */
class CarPlayActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            val pad = (24 * resources.displayMetrics.density).toInt()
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
        }

        root.addView(title)
        root.addView(subtitle)
        setContentView(root)
    }
}
