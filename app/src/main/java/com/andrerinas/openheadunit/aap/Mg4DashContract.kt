package com.andrerinas.openheadunit.aap

import android.content.Context
import com.andrerinas.openheadunit.utils.AppLog

/**
 * What MG4Link and MG4Dash say to each other about gestures from the top of the screen. The two
 * apps are independent, and each works without the other; these names are the whole agreement, so
 * a test pins them (a renamed one would silently break the other app).
 */
object Mg4DashContract {
    const val MG4DASH_PACKAGE = "app.mg4dash"

    // MG4Link to MG4Dash.
    const val ACTION_LINK_IMMERSIVE = "app.mg4dash.LINK_IMMERSIVE"
    const val ACTION_SHORTCUTS_PULL = "app.mg4dash.SHORTCUTS_PULL"

    /**
     * 1 while the car's pull-down over Android Auto is switched on (the top of the screen is left to
     * the car: MG4Dash makes its strip transparent to touches), 0 otherwise. Global setting, kept up
     * to date when the option changes and at start.
     */
    const val GLOBAL_CAR_PULLDOWN = "mg4link_car_pulldown"

    // MG4Dash to MG4Link.
    /** MG4Dash's strip: 1 while it is on. Read here, written by MG4Dash. */
    const val GLOBAL_SHORTCUTS_STRIP = "mg4dash_shortcuts_strip"

    /**
     * MG4Dash's Keep climate on: 1 while it keeps the car on and locked with the driver away, 0
     * when it ends (unlocked, driving, time limit). Read here, written by MG4Dash. While it holds,
     * MG4Link leaves the phone alone (no session, no wake-up, hotspot off) and starts again as at
     * a car start when it ends: the phone passing by no longer takes the music, and the return
     * no longer depends on a reconnection made while the car stayed on (#98).
     */
    const val GLOBAL_CLIMATE_HOLD = "mg4dash_climate_hold"

    /**
     * MG4Dash's True SOC: `1;<on|off>;<t0>,<t5>,...,<t100>`, the share of the energy really left at
     * each 5 % of the car's own, 21 numbers with a decimal point rising from 0.0 to 100.0. Read
     * here, written by MG4Dash (plan shared by both apps, 17 Dec 2026). While it is on, MG4Link
     * shows and sends every battery level in that scale (see vehicle/TrueSoc).
     */
    const val GLOBAL_TRUE_SOC = "mg4_true_soc"

    /**
     * MG4Dash's theme, written when it changes: numbers separated by commas, the third being 1 in
     * light and 0 in dark. Read here: night mode Like the car follows it, so both switch together.
     */
    const val GLOBAL_THEME = "mg4dash_theme"

    /** True when MG4Dash shows its dark theme, false for the light one, null when it does not say. */
    fun themeNight(value: String?): Boolean? = when (value?.split(",")?.getOrNull(2)?.trim()) {
        "0" -> true
        "1" -> false
        else -> null
    }

    // Both ways.
    /**
     * The car's battery both apps use: `<51|64|77>;<auto|manual>;<dash|link>`, `;old` at the end for
     * a choice taken over from an older version. Written by either app (see vehicle/SharedBattery).
     */
    const val GLOBAL_BATTERY = "mg4_battery"

    /**
     * Whether Keep climate on holds Android Auto. Only in Park (or gear unknown): a value left at 1
     * by an MG4Dash that stopped can never keep Android Auto away while driving.
     */
    fun climateHolds(value: Int, gearRaw: Int?): Boolean =
        value == 1 && (gearRaw == null || gearRaw == VehicleSensors.RAW_PARK)

    /**
     * Explicit broadcast MG4Dash sends when three fingers slid down from the top of the screen, over
     * the car's status bar where MG4Link receives no touch. Sent to this package, protected by
     * [PERMISSION_USER_DISCONNECT] (signature). Ignored when no session is up.
     */
    const val ACTION_USER_DISCONNECT = "com.allgo.app.androidauto.USER_DISCONNECT"
    const val PERMISSION_USER_DISCONNECT = "com.allgo.app.androidauto.permission.USER_DISCONNECT"

    fun carPullDownValue(enabled: Boolean): Int = if (enabled) 1 else 0

    /** Whether a received broadcast makes MG4Link disconnect: the right action, and a session to end. */
    fun shouldDisconnect(action: String?, sessionUp: Boolean): Boolean =
        action == ACTION_USER_DISCONNECT && sessionUp

    /**
     * What to publish when the option changes: the new value at once only with no projection screen
     * open (an open one keeps the name it opened under, and tells MG4Dash itself at its next opening);
     * null otherwise.
     */
    fun valueToPublishOnChange(enabled: Boolean, openScreens: Int): Int? =
        if (openScreens <= 0) carPullDownValue(enabled) else null

    fun publishCarPullDown(context: Context, enabled: Boolean) = publish(context, carPullDownValue(enabled))

    fun publishCarPullDownOnChange(context: Context, enabled: Boolean, openScreens: Int) {
        valueToPublishOnChange(enabled, openScreens)?.let { publish(context, it) }
    }

    private fun publish(context: Context, value: Int) {
        try {
            android.provider.Settings.Global.putInt(context.contentResolver, GLOBAL_CAR_PULLDOWN, value)
        } catch (e: Exception) {
            // Not a platform-signed build: MG4Dash then simply never sees the setting.
            AppLog.w("Car pull-down state for MG4 Dash: ${e.javaClass.simpleName} ${e.message ?: ""}")
        }
    }
}
