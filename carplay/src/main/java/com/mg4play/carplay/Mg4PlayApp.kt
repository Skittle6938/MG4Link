package com.mg4play.carplay

import android.app.Application
import android.util.Log
import com.evsuite.hardware.EVHardware

/**
 * Application entrypoint for MG4Play (`com.allgo.carplay.service`).
 * Direct-Boot safe: avoids reading credential-encrypted preferences during [onCreate].
 */
open class Mg4PlayApp : Application() {

    override fun onCreate() {
        super.onCreate()
        runCatching {
            EVHardware.init(this, telemetryOnly = true)
        }.onFailure { err ->
            Log.w(TAG, "EVHardware init skipped: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "MG4Play"
    }
}
