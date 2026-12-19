package com.andrerinas.openheadunit.connection

import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * The car switches every USB phone to Android Auto mode itself (#115): at each attach its rui
 * service hands the device to [PACKAGE], which sends the same request as MG4Link within 100 ms.
 * Two requests at once reached a wireless adapter, which dropped off the bus and came back about
 * 30 s later, again and again. So the car goes first, and MG4Link only asks when the device is
 * still in its normal mode [com.andrerinas.openheadunit.aap.AapService]'s attach check later.
 *
 * Also keeps, for the log, who switched a device: MG4Link or something else.
 */
object CarUsbSwitch {
    const val PACKAGE = "com.yfve.server.devicemanager"

    /** MG4Link's service listens to USB attaches, so its later check makes up for a car that does nothing. */
    @Volatile var serviceWatching = false

    private var attachedAtMs: Long? = null
    private var leftAtMs: Long? = null
    private var sent = false

    /** Whether a device just plugged in is left to the car at first. */
    fun goesFirst(context: Context): Boolean = serviceWatching && installed(context)

    private fun installed(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    /** A device came in normal mode. */
    @Synchronized
    fun onNormalAttach(nowMs: Long = SystemClock.elapsedRealtime()) {
        attachedAtMs = nowMs
        leftAtMs = null
        sent = false
    }

    /** MG4Link sends its own request. */
    @Synchronized
    fun onOwnRequest() { sent = true }

    /** A device in normal mode left; the line for the log, null when its attach was not seen. */
    @Synchronized
    fun onNormalDetach(nowMs: Long = SystemClock.elapsedRealtime()): String? {
        val attached = attachedAtMs ?: return null
        attachedAtMs = null
        leftAtMs = nowMs
        return "USB: normal mode left after ${nowMs - attached} ms, MG4Link's request sent: ${if (sent) "yes" else "no"}"
    }

    /** A device came in Android Auto mode; the line for the log, null when no device had just left. */
    @Synchronized
    fun onAccessoryAttach(nowMs: Long = SystemClock.elapsedRealtime()): String? {
        val left = leftAtMs ?: return null
        leftAtMs = null
        return "USB: Android Auto mode ${nowMs - left} ms after normal mode, switched by ${if (sent) "MG4Link or the car" else "the car or the device"}"
    }

    fun log(line: String?) { if (line != null) AppLog.i("$line (#115)") }
}
