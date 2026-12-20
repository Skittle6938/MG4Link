package com.andrerinas.openheadunit.aap

/** When a cable link the phone no longer answers on may be reset (see AapService.resetDeadUsbLink). */
internal object UsbLinkResetPolicy {
    /** Lets the failed connection close the device before it is opened again for the reset. */
    const val SETTLE_MS = 300L

    /** A reset that did not bring the phone back is not repeated before this. */
    const val COOLDOWN_MS = 60_000L

    /** After the reset, when to look for the phone again if no attach event came. */
    const val RESCAN_MS = 2_000L

    /** Wireless takes over when USB is not back this long after a reconnection over the cable. */
    const val USB_FALLBACK_MS = 15_000L

    /**
     * Whether a reconnection for new settings leaves out the bye-bye. After one, a wireless adapter
     * took 1 to 3 minutes to come back, against about 20 s when its link simply dropped (#115): the
     * phone seems to take the bye-bye for the driver leaving Android Auto. Only for an [adapter]
     * over USB, and only when the link can be reset, which then ends the session in its place.
     */
    fun skipsGoodbye(adapter: Boolean, overUsb: Boolean, nowMs: Long, lastResetMs: Long): Boolean =
        adapter && overUsb && mayReset(nowMs, lastResetMs)

    fun mayReset(nowMs: Long, lastResetMs: Long): Boolean = lastResetMs == 0L || nowMs - lastResetMs >= COOLDOWN_MS
}
