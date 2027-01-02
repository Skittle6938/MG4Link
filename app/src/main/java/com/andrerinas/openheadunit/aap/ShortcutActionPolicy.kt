package com.andrerinas.openheadunit.aap

import java.util.Locale

/**
 * Pure routing and anti-surprise policy for launcher and steering-wheel app shortcuts
 * (e.g. MG4Control).
 */
object ShortcutActionPolicy {
    const val ACTION_CONNECT = "com.andrerinas.openheadunit.ACTION_CONNECT"
    const val ACTION_DISCONNECT = AapService.ACTION_DISCONNECT
    const val ACTION_TOGGLE_CONNECTION = "com.andrerinas.openheadunit.ACTION_TOGGLE_CONNECTION"
    const val ACTION_STOP_SERVICE = AapService.ACTION_STOP_SERVICE
    const val EXTRA_FROM_SHORTCUT = "com.andrerinas.openheadunit.EXTRA_FROM_SHORTCUT"

    /** Sentinel for an unset elapsed-realtime timestamp. */
    const val NO_TIMESTAMP = -1L

    /** Ignore duplicate toggle presses right after a shortcut-initiated connect starts. */
    const val TOGGLE_CONNECTING_DEBOUNCE_MS = 1_500L

    /** Ignore accidental toggle presses right after a shortcut-initiated session connects. */
    const val TOGGLE_POST_CONNECT_GRACE_MS = 3_000L

    /** Maximum delay between shortcut connect start and Connected to correlate the session. */
    const val SHORTCUT_CONNECT_CORRELATION_WINDOW_MS = 30_000L

    enum class Decision {
        CONNECT,
        CANCEL_CONNECTING,
        DISCONNECT,
        STOP_SERVICE,
        IGNORE_DEBOUNCE,
        IGNORE_POST_CONNECT_GRACE,
        IGNORE_ALREADY_BUSY,
        IGNORE_UNKNOWN,
    }

    data class BluetoothCandidate(
        val address: String,
        val isApple: Boolean,
        val wirelessAllowed: Boolean,
    )

    data class WirelessTarget(
        val address: String,
        val isConnectedNow: Boolean,
        val isFallback: Boolean,
    )

    /**
     * Action that [com.andrerinas.openheadunit.main.ShortcutActionActivity] should forward straight
     * to [AapService]. Toggle and connect decisions are made inside [AapService] where full
     * connecting, poke, and grace-window state is known.
     */
    fun forwardServiceAction(shortcutAction: String?): String? = when (shortcutAction) {
        ACTION_CONNECT,
        ACTION_DISCONNECT,
        ACTION_TOGGLE_CONNECTION,
        ACTION_STOP_SERVICE -> shortcutAction
        else -> null
    }

    /**
     * Pure state-machine decision for shortcut actions received by [AapService].
     *
     * - [ACTION_DISCONNECT] is always immediate and never blocked by debounce or grace windows.
     * - [ACTION_TOGGLE_CONNECTION] ignores rapid bounce presses while a shortcut connect has been
     *   in flight for less than [TOGGLE_CONNECTING_DEBOUNCE_MS], cancels an in-flight connection
     *   once that window has passed, and ignores accidental presses for
     *   [TOGGLE_POST_CONNECT_GRACE_MS] after a shortcut-initiated session transitions to connected.
     */
    fun decide(
        shortcutAction: String?,
        isConnected: Boolean,
        isConnecting: Boolean,
        shortcutConnectRequestedAtMs: Long = NO_TIMESTAMP,
        shortcutConnectedAtMs: Long = NO_TIMESTAMP,
        nowMs: Long = 0L,
    ): Decision {
        val inConnectingDebounce = isWithinWindow(
            startedAtMs = shortcutConnectRequestedAtMs,
            nowMs = nowMs,
            windowMs = TOGGLE_CONNECTING_DEBOUNCE_MS,
        )
        val inPostConnectGrace = isWithinWindow(
            startedAtMs = shortcutConnectedAtMs,
            nowMs = nowMs,
            windowMs = TOGGLE_POST_CONNECT_GRACE_MS,
        )
        return when (shortcutAction) {
            ACTION_STOP_SERVICE -> Decision.STOP_SERVICE
            ACTION_DISCONNECT -> if (!isConnected && isConnecting) {
                Decision.CANCEL_CONNECTING
            } else {
                Decision.DISCONNECT
            }
            ACTION_CONNECT -> if (isConnected || isConnecting || inConnectingDebounce) {
                Decision.IGNORE_ALREADY_BUSY
            } else {
                Decision.CONNECT
            }
            ACTION_TOGGLE_CONNECTION -> when {
                isConnected -> if (
                    inPostConnectGrace ||
                    (shortcutConnectedAtMs == NO_TIMESTAMP && inConnectingDebounce)
                ) {
                    Decision.IGNORE_POST_CONNECT_GRACE
                } else {
                    Decision.DISCONNECT
                }
                isConnecting -> if (inConnectingDebounce) {
                    Decision.IGNORE_DEBOUNCE
                } else {
                    Decision.CANCEL_CONNECTING
                }
                inConnectingDebounce -> Decision.IGNORE_DEBOUNCE
                else -> Decision.CONNECT
            }
            else -> Decision.IGNORE_UNKNOWN
        }
    }

    /**
     * Whether a transition to Connected at [nowMs] should arm the post-connect toggle grace window
     * because a shortcut connect was requested recently.
     */
    fun shouldRecordShortcutConnected(
        shortcutConnectRequestedAtMs: Long,
        shortcutConnectedAtMs: Long,
        nowMs: Long,
    ): Boolean = shortcutConnectedAtMs == NO_TIMESTAMP && isWithinWindow(
        startedAtMs = shortcutConnectRequestedAtMs,
        nowMs = nowMs,
        windowMs = SHORTCUT_CONNECT_CORRELATION_WINDOW_MS,
    )

    /**
     * Resolves which Bluetooth phone to poke for a manual shortcut connect:
     * 1. Highest-priority remembered phone currently connected over Bluetooth and allowed wireless.
     * 2. First remembered phone still bonded (when [bondedDevices] is known), non-Apple, and
     *    allowed wireless (even if not currently reported connected).
     * 3. Fallback: first currently connected non-Apple bonded device allowed wireless (never
     *    persisted into auto-start settings).
     *
     * Returns `null` when Bluetooth is disabled/unavailable or only Apple / disallowed devices exist.
     */
    fun selectWirelessTarget(
        rememberedMacs: Collection<String>,
        rememberedWirelessAllowed: (String) -> Boolean,
        connectedBonded: List<BluetoothCandidate>,
        bondedDevices: List<BluetoothCandidate>? = null,
        bluetoothEnabled: Boolean = true,
    ): WirelessTarget? {
        if (!bluetoothEnabled) return null

        val connectedByMac = connectedBonded
            .filter { it.address.isNotBlank() }
            .associateBy { it.address.uppercase(Locale.ROOT) }
        val bondedByMac = bondedDevices
            ?.filter { it.address.isNotBlank() }
            ?.associateBy { it.address.uppercase(Locale.ROOT) }

        val allowedRemembered = rememberedMacs.filter { mac ->
            if (mac.isBlank() || !rememberedWirelessAllowed(mac)) return@filter false
            val upper = mac.uppercase(Locale.ROOT)
            if (connectedByMac[upper]?.isApple == true) return@filter false
            if (bondedByMac != null) {
                val bondedCandidate = bondedByMac[upper] ?: return@filter false
                if (bondedCandidate.isApple) return@filter false
            }
            true
        }
        val linkedRemembered = allowedRemembered.firstOrNull { mac ->
            connectedByMac[mac.uppercase(Locale.ROOT)] != null
        }
        if (linkedRemembered != null) {
            return WirelessTarget(
                address = linkedRemembered,
                isConnectedNow = true,
                isFallback = false,
            )
        }
        val firstRemembered = allowedRemembered.firstOrNull()
        if (firstRemembered != null) {
            return WirelessTarget(
                address = firstRemembered,
                isConnectedNow = false,
                isFallback = false,
            )
        }
        val fallback = connectedBonded.firstOrNull {
            it.address.isNotBlank() && !it.isApple && it.wirelessAllowed
        }
        return fallback?.let {
            WirelessTarget(
                address = it.address,
                isConnectedNow = true,
                isFallback = true,
            )
        }
    }

    private fun isWithinWindow(startedAtMs: Long, nowMs: Long, windowMs: Long): Boolean =
        startedAtMs != NO_TIMESTAMP && nowMs >= startedAtMs && (nowMs - startedAtMs) < windowMs
}
