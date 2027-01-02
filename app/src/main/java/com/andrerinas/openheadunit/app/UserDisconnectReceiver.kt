package com.andrerinas.openheadunit.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.andrerinas.openheadunit.utils.AppLog

/**
 * MG4Dash saw three fingers slide down from the top of the screen, over the car's status bar where
 * MG4Link gets no touch: it asks MG4Link to disconnect, as its own three finger gesture does.
 * Also used by MG4Play with [ProjectionCoexistenceContract.EXTRA_SILENT_YIELD] when the driver
 * switches directly to CarPlay (disconnects silently without popping MainActivity on top or
 * tearing down the shared 5 GHz SoftAP).
 * Guarded by a signature permission in the manifest; ignored when no session is up (except a
 * silent peer yield, which also releases any early wireless bring-up lease).
 */
class UserDisconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val commManager = App.provide(context).commManager
        val sessionUp = commManager.isConnected || commManager.isBusy
        val silentYield = intent.getBooleanExtra(ProjectionCoexistenceContract.EXTRA_SILENT_YIELD, false)
        if (silentYield && intent.action == Mg4DashContract.ACTION_USER_DISCONNECT) {
            AppLog.i("Peer projection app asked MG4Link to yield silently (session=$sessionUp)")
            AapService.onSilentYieldRequested(context)
            if (sessionUp) {
                commManager.disconnect(
                    sendByeBye = true,
                    isUserExit = true,
                    silentYield = true,
                )
            }
            return
        }
        if (!Mg4DashContract.shouldDisconnect(intent.action, sessionUp)) {
            AppLog.i("MG4 Dash disconnect request ignored (action=${intent.action}, session=$sessionUp)")
            return
        }
        AppLog.i("MG4 Dash asked to disconnect (three fingers from the top)")
        commManager.disconnect(sendByeBye = true)
        context.startActivity(
            Intent(context, com.andrerinas.openheadunit.main.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
    }
}
