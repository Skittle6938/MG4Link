package com.andrerinas.openheadunit.aap

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.connection.PhonePriority
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper

/**
 * Connects Android Auto again, for what the phone only reads when it connects (screen size,
 * settings, the cluster display's shape): a bye-bye, then a call to the phone once the service
 * has re-armed wireless, as the home screen's connect button does.
 */
object ProjectionReconnect {
    private const val POKE_DELAY_MS = 2_500L

    fun reconnect(context: Context, what: String) {
        val app = context.applicationContext
        val provider = App.provide(app)
        if (!provider.commManager.isConnected) return
        AppLog.i("ProjectionReconnect: reconnecting to apply $what")
        // The phone of this wireless session is the one to call back, not the first in the list.
        val sessionPhone = com.andrerinas.openheadunit.utils.PhoneProfiles.wirelessPhone
        if (UsbLinkResetPolicy.skipsGoodbye(
                adapter = provider.settings.dongleBluetoothGuard,
                overUsb = !provider.commManager.isWirelessSession,
                nowMs = android.os.SystemClock.elapsedRealtime(),
                lastResetMs = AapService.lastUsbLinkResetMs)) {
            // The service resets the link and the adapter comes back by itself: calling the phone
            // over Bluetooth would only compete with it.
            AppLog.i("ProjectionReconnect: wireless adapter - no bye-bye, the USB link is reset instead (#115)")
            provider.commManager.disconnect(sendByeBye = false, isUserExit = false)
            return
        }
        // Not a user exit: the service re-arms wireless at once and the phone comes back.
        provider.commManager.disconnect(sendByeBye = true, isUserExit = false)
        // The phone does not come back by itself after a bye-bye: call it.
        val linked = try {
            BluetoothHelper.connectedBondedDevices(app).map { it.address }
        } catch (_: SecurityException) {
            emptyList()
        }
        // Not a phone whose own settings say USB only (#90).
        val macs = provider.settings.autoStartBluetoothDeviceMacs
            .filter { com.andrerinas.openheadunit.utils.PhoneProfiles.allowsWireless(app, it, userAsked = true) }
        val mac = sessionPhone ?: PhonePriority.pick(macs, linked) ?: macs.firstOrNull() ?: return
        Handler(Looper.getMainLooper()).postDelayed({
            androidx.core.content.ContextCompat.startForegroundService(app,
                Intent(app, AapService::class.java).apply {
                    action = AapService.ACTION_NATIVE_AA_POKE
                    putExtra(AapService.EXTRA_MAC, mac)
                })
        }, POKE_DELAY_MS)
    }
}
