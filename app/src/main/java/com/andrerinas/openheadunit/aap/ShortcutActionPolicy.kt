package com.andrerinas.openheadunit.aap

/**
 * Pure routing policy for launcher/steering-wheel app shortcuts (e.g. MG4Control).
 */
object ShortcutActionPolicy {
    const val ACTION_CONNECT = "com.andrerinas.openheadunit.ACTION_CONNECT"
    const val ACTION_DISCONNECT = AapService.ACTION_DISCONNECT
    const val ACTION_TOGGLE_CONNECTION = "com.andrerinas.openheadunit.ACTION_TOGGLE_CONNECTION"
    const val ACTION_STOP_SERVICE = AapService.ACTION_STOP_SERVICE

    fun resolveServiceAction(shortcutAction: String?, isBusy: Boolean): String? = when (shortcutAction) {
        ACTION_CONNECT -> if (isBusy) null else ACTION_CONNECT
        ACTION_DISCONNECT -> ACTION_DISCONNECT
        ACTION_TOGGLE_CONNECTION -> if (isBusy) ACTION_DISCONNECT else ACTION_CONNECT
        ACTION_STOP_SERVICE -> ACTION_STOP_SERVICE
        else -> null
    }
}
