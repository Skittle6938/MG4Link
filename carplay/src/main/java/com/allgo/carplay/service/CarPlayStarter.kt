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
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        Log.i(TAG, "MG4Play starter triggered ($action); arming CarPlayService")
        val serviceIntent = Intent(context, CarPlayService::class.java)
            .putExtra(CarPlayService.EXTRA_FOREGROUND, true)
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            Log.w(TAG, "startForegroundService failed on $action (${err.message}); trying plain startService")
            runCatching { context.startService(Intent(context, CarPlayService::class.java)) }
        }
    }

    companion object {
        private const val TAG = "MG4PlayStarter"
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        const val ACTION_MTK_BOOT_IPO = "com.mediatek.intent.action.BOOT_IPO"
        const val ACTION_MTK_QUICKBOOT_POWERON = "com.mediatek.intent.action.QUICKBOOT_POWERON"

        internal val SUPPORTED_ACTIONS: Set<String> = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_QUICKBOOT_POWERON,
            ACTION_MTK_BOOT_IPO,
            ACTION_MTK_QUICKBOOT_POWERON,
        )
    }
}
