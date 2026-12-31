package com.allgo.carplay.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Boot receiver matching stock AllGo CarPlay's component name
 * (`com.allgo.carplay.service.CarPlayStarter`).
 *
 * Phase 1 stays idle at boot until Phase 2 wires `com.allgo.rui` registration and Phase 3
 * enables wireless CarPlay auto-connect.
 */
class CarPlayStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "MG4Play boot completed (Phase 1 foundation)")
    }

    companion object {
        private const val TAG = "MG4PlayStarter"
    }
}
