package com.allgo.carplay.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Boot receiver matching stock AllGo CarPlay's component name
 * (`com.allgo.carplay.service.CarPlayStarter`).
 *
 * Arms [CarPlayService] in the background after boot so wireless Bluetooth RFCOMM and wired `usb0`
 * CarPlay listeners are ready without claiming the shared radio lease until an iPhone connects.
 */
class CarPlayStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "MG4Play boot completed; arming CarPlayService")
        val serviceIntent = Intent(context, CarPlayService::class.java)
            .putExtra(CarPlayService.EXTRA_FOREGROUND, true)
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            Log.w(TAG, "startForegroundService failed at boot (${err.message}); trying plain startService")
            runCatching { context.startService(Intent(context, CarPlayService::class.java)) }
        }
    }

    companion object {
        private const val TAG = "MG4PlayStarter"
    }
}
