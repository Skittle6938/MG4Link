package com.mg4play.carplay.session

import com.mg4play.carplay.logging.Mg4PlayLog
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/** Describes an active MG4 native kernel wired CarPlay interface (`usb0`, `g_iap_ncm`). */
data class Mg4WiredInterface(
    val name: String,
    val ipv6Scoped: String,
    val ipv6Unscoped: String,
)

/**
 * Monitors MG4's native kernel wired CarPlay interface (`usb0`, brought up by `com.allgo.rui` +
 * `DeviceManagerService` when an iPhone switches to `sys.usb.config=carplay_allgo`).
 *
 * When `usb0` appears, exposes the scoped IPv6 link-local address for per-interface Bonjour
 * advertisement on port `7001`, and provides a fallback `allgo.usb.interface=up` helper if
 * stock `UsbCarPlayDevice` did not bring `usb0` up after the grace period.
 */
class Mg4WiredUsbMonitor(
    private val onInterfaceChanged: (Mg4WiredInterface?) -> Unit,
) {

    private val running = AtomicBoolean(false)
    private val inspectLock = Any()
    @Volatile private var worker: Thread? = null
    @Volatile private var lastDetected: Mg4WiredInterface? = null
    @Volatile private var lastCarplayRoleActive = false
    @Volatile private var setupTriggeredForLink = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread(::pollLoop, "mg4play-usb0-monitor").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.interrupt()
        worker = null
        synchronized(inspectLock) {
            lastDetected = null
            lastCarplayRoleActive = false
            setupTriggeredForLink = false
        }
    }

    /** Immediate check triggered when MirroringControl reports USB attach/detach. */
    fun checkNow(): Mg4WiredInterface? = inspectOnce()

    /**
     * Forces a real `allgo.usb.interface` property transition (`setup` -> sleep 150 ms -> `up`)
     * so `carplay.rc` re-runs `setiface.sh setup` (`accept_dad=0`, `accept_ra=0`) and
     * `setiface.sh up` (`ifconfig usb0 up`, IPv6 default route/rule).
     */
    fun ensureUsb0UpCycle(shouldContinue: () -> Boolean = { true }): Boolean {
        val currentState = readSystemProperty(PROP_ALLGO_USB_INTERFACE)
        val ok = runUsb0UpCycle(
            currentState = currentState,
            writeState = ::writeSystemProperty,
            sleepMs = { ms -> Thread.sleep(ms) },
            log = { msg -> Mg4PlayLog.i(TAG, msg) },
            shouldContinue = shouldContinue,
        )
        return ok
    }

    /**
     * Fallback helper invoked ONLY if `usb0` still lacks an IPv6 link-local address after the
     * grace period following `MirroringControlService` `CB_ON_DEVICE_CONNECTED`.
     */
    fun triggerAllgoUsbUpFallback() {
        ensureUsb0UpCycle()
    }

    private fun pollLoop() {
        while (running.get()) {
            inspectOnce()
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun inspectOnce(): Mg4WiredInterface? {
        var changed = false
        var current: Mg4WiredInterface? = null
        synchronized(inspectLock) {
            val usbConfig = readSystemProperty("sys.usb.config")
            val carplayRoleActive = usbConfig.contains("carplay", ignoreCase = true)
            if (carplayRoleActive != lastCarplayRoleActive) {
                lastCarplayRoleActive = carplayRoleActive
                Mg4PlayLog.i(
                    TAG,
                    "USB role-switch state changed: carplayRole=$carplayRoleActive (sys.usb.config='$usbConfig')",
                )
            }
            val found = if (carplayRoleActive) findActiveWiredInterface() else null

            if (carplayRoleActive && !setupTriggeredForLink && found == null && hasWiredInterfacePresent()) {
                setupTriggeredForLink = true
                val currentState = readSystemProperty("allgo.usb.interface")
                if (!currentState.equals("up", ignoreCase = true) &&
                    !currentState.equals("setup", ignoreCase = true)
                ) {
                    triggerAllgoUsbSetup()
                }
            } else if (!carplayRoleActive) {
                setupTriggeredForLink = false
            }

            if (found != lastDetected) {
                lastDetected = found
                changed = true
                Mg4PlayLog.i(
                    TAG,
                    if (found != null) "Wired CarPlay interface up: ${found.name} (${found.ipv6Scoped})"
                    else "Wired CarPlay interface down",
                )
            }
            current = found
        }
        if (changed) {
            onInterfaceChanged(current)
        }
        return current
    }

    private fun triggerAllgoUsbSetup() {
        if (writeSystemProperty(PROP_ALLGO_USB_INTERFACE, "setup")) {
            Mg4PlayLog.i(TAG, "Triggered allgo.usb.interface=setup for fast usb0 IPv6 bring-up")
        }
    }

    private fun writeSystemProperty(key: String, value: String): Boolean = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        sp.getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
        true
    }.onFailure { err ->
        Mg4PlayLog.w(TAG, "Setting $key=$value failed: ${err.message}")
    }.getOrDefault(false)

    internal data class Candidate(val name: String, val ipv6LinkLocal: String?)

    companion object {
        private const val TAG = "MG4PlayUsb0"
        private const val PROP_ALLGO_USB_INTERFACE = "allgo.usb.interface"
        private const val POLL_INTERVAL_MS = 2_000L
        internal const val USB0_UP_CYCLE_DELAY_MS = 150L

        internal fun readSystemProperty(key: String): String = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java, String::class.java)
                .invoke(null, key, "") as? String
        }.getOrNull().orEmpty()

        internal fun runUsb0UpCycle(
            currentState: String,
            writeState: (key: String, value: String) -> Boolean,
            sleepMs: (Long) -> Unit,
            log: (String) -> Unit,
            shouldContinue: () -> Boolean = { true },
        ): Boolean {
            if (!shouldContinue()) return false
            if (!currentState.equals("setup", ignoreCase = true)) {
                if (!writeState(PROP_ALLGO_USB_INTERFACE, "setup")) return false
                log("usb0 up-cycle: $PROP_ALLGO_USB_INTERFACE '$currentState' -> 'setup'")
            } else {
                log("usb0 up-cycle: $PROP_ALLGO_USB_INTERFACE already 'setup'; advancing to 'up'")
            }
            try {
                sleepMs(USB0_UP_CYCLE_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (!shouldContinue()) {
                log("usb0 up-cycle aborted before 'up'")
                return false
            }
            if (!writeState(PROP_ALLGO_USB_INTERFACE, "up")) return false
            log("usb0 up-cycle: $PROP_ALLGO_USB_INTERFACE -> 'up'")
            return true
        }

        fun findActiveWiredInterface(): Mg4WiredInterface? {
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
                .getOrDefault(emptyList())
            val candidates = ifaces.mapNotNull { nif ->
                val up = runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)
                if (!up) return@mapNotNull null
                val v6 = nif.inetAddresses.toList()
                    .filterIsInstance<Inet6Address>()
                    .firstOrNull { it.isLinkLocalAddress }
                    ?.hostAddress
                    ?.substringBefore('%')
                Candidate(nif.name, v6)
            }
            return selectWiredInterface(candidates)
        }

        internal fun selectWiredInterface(candidates: List<Candidate>): Mg4WiredInterface? {
            val match = candidates.firstOrNull { isWiredUsbCarPlayName(it.name) && !it.ipv6LinkLocal.isNullOrBlank() }
                ?: return null
            val unscoped = match.ipv6LinkLocal!!.substringBefore('%')
            return Mg4WiredInterface(
                name = match.name,
                ipv6Scoped = "$unscoped%${match.name}",
                ipv6Unscoped = unscoped,
            )
        }

        internal fun isWiredUsbCarPlayName(name: String): Boolean {
            val lower = name.lowercase()
            return lower == "usb0" || lower == "ncm0" || lower.startsWith("usb") && lower.length <= 5
        }

        internal fun hasWiredInterfacePresent(): Boolean {
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
                .getOrDefault(emptyList())
            return ifaces.any { isWiredUsbCarPlayName(it.name) }
        }
    }
}
