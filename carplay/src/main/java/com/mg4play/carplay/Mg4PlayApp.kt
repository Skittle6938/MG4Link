package com.mg4play.carplay

import android.app.Application
import com.evsuite.hardware.EVHardware
import com.mg4play.carplay.logging.Mg4PlayLog

/**
 * Application entrypoint for MG4Play (`com.allgo.carplay.service`).
 * Direct-Boot safe: avoids reading credential-encrypted preferences during [onCreate].
 */
open class Mg4PlayApp : Application() {

    override fun onCreate() {
        super.onCreate()
        runCatching { Mg4PlayLog.init(this) }
        runCatching {
            EVHardware.init(this, telemetryOnly = true)
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "EVHardware init skipped: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "MG4Play"
    }
}
