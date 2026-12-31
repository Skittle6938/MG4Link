package com.andrerinas.openheadunit.contract

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/**
 * Shared coexistence contract between MG4Link (`com.allgo.app.androidauto`) and
 * MG4Play (`com.allgo.carplay.service`) on the MG4 head unit.
 *
 * Both apps run under `android.uid.system` and share a single Wi-Fi SoftAP radio (MT6630),
 * Bluetooth stack, and SAIC audio amp. This contract lets either app detect when the peer is
 * connecting or active, yield the shared radio without deadlock across crashes or reboots,
 * and request a clean silent disconnect when the driver explicitly switches phones.
 */
object ProjectionCoexistenceContract {

    const val PACKAGE_ANDROID_AUTO = "com.allgo.app.androidauto"
    const val PACKAGE_CARPLAY = "com.allgo.carplay.service"

    // --- MG4Link (Android Auto) signed broadcasts ---
    const val ACTION_AA_SESSION_STATE = "$PACKAGE_ANDROID_AUTO.SESSION_STATE"
    const val ACTION_AA_QUERY_SESSION_STATE = "$PACKAGE_ANDROID_AUTO.QUERY_SESSION_STATE"
    const val PERMISSION_AA_SESSION_STATE = "$PACKAGE_ANDROID_AUTO.permission.SESSION_STATE"
    const val ACTION_AA_USER_DISCONNECT = "$PACKAGE_ANDROID_AUTO.USER_DISCONNECT"
    const val PERMISSION_AA_USER_DISCONNECT = "$PACKAGE_ANDROID_AUTO.permission.USER_DISCONNECT"

    // --- MG4Play (Apple CarPlay) signed broadcasts ---
    const val ACTION_CARPLAY_SESSION_STATE = "$PACKAGE_CARPLAY.SESSION_STATE"
    const val ACTION_CARPLAY_QUERY_SESSION_STATE = "$PACKAGE_CARPLAY.QUERY_SESSION_STATE"
    const val PERMISSION_CARPLAY_SESSION_STATE = "$PACKAGE_CARPLAY.permission.SESSION_STATE"
    const val ACTION_CARPLAY_USER_DISCONNECT = "$PACKAGE_CARPLAY.USER_DISCONNECT"
    const val PERMISSION_CARPLAY_USER_DISCONNECT = "$PACKAGE_CARPLAY.permission.USER_DISCONNECT"

    // --- Shared broadcast extras ---
    const val EXTRA_CONNECTED = "connected"
    const val EXTRA_TRANSPORT = "transport"
    const val EXTRA_PHASE = "phase"
    /**
     * Boolean extra set on peer `USER_DISCONNECT` broadcasts so the yielding app disconnects
     * silently in the background instead of popping its own launcher/home activity on top of
     * the newly selected projection app.
     */
    const val EXTRA_SILENT_YIELD = "silent_yield"
    const val TRANSPORT_WIRELESS = "wireless"
    const val TRANSPORT_USB = "usb"
    const val PHASE_IDLE = "idle"
    const val PHASE_CONNECTING = "connecting"
    const val PHASE_CONNECTED = "connected"

    /**
     * Crash- and reboot-safe radio/session ownership lease stored in [Settings.Global]:
     * `"<package>:<bootCount>:<pid>:<phase>:<elapsedRealtimeMs>"`.
     */
    const val GLOBAL_PROJECTION_OWNER = "mg4_projection_owner"

    /** A `connecting` lease expires automatically so a stalled handshake never locks out the peer. */
    const val CONNECTING_LEASE_TTL_MS = 120_000L

    /** Reject leases stamped significantly ahead of current uptime (clock anomaly / stale value). */
    const val REBOOT_CLOCK_TOLERANCE_MS = 60_000L

    /** Known Apple Bluetooth service UUIDs (iAP2, Wireless CarPlay, ANCS, AMS). */
    val APPLE_BT_UUIDS: Set<String> = setOf(
        "00000000-deca-fade-deca-deafdecacafe", // iAP2
        "ec884348-cd41-40a2-9727-575d50bf1fd3", // Wireless CarPlay
        "7905f431-b5ce-4e99-a40f-4b1e122d00d0", // ANCS
        "89d3502b-0f36-433a-8ef4-c502ad55f8dc", // AMS
    )

    private val APPLE_NAME_REGEX = Regex("(?i)(^|[^a-z])(iphone|ipad)")

    /** Shared Apple Bluetooth device classifier so MG4Link ignores iPhones and MG4Play targets them. */
    @JvmStatic
    fun isAppleBluetoothDevice(name: String?, uuids: Collection<String>): Boolean {
        if (uuids.any { it.trim().lowercase() in APPLE_BT_UUIDS }) return true
        val cleanName = name?.trim().orEmpty()
        return cleanName.isNotEmpty() && APPLE_NAME_REGEX.containsMatchIn(cleanName)
    }

    data class OwnerLease(
        val ownerPackage: String,
        val bootCount: Int,
        val pid: Int,
        val phase: String,
        val elapsedRealtimeMs: Long,
    ) {
        fun encode(): String = "$ownerPackage:$bootCount:$pid:$phase:$elapsedRealtimeMs"
    }

    @JvmStatic
    fun parseOwnerLease(raw: String?): OwnerLease? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(':')
        if (parts.size != 5) return null
        val pkg = parts[0].trim()
        val bootCount = parts[1].toIntOrNull() ?: return null
        val pid = parts[2].toIntOrNull() ?: return null
        val phase = parts[3].trim()
        val elapsed = parts[4].toLongOrNull() ?: return null
        if (pkg.isEmpty() || bootCount < 0 || pid <= 0 || elapsed < 0L) return null
        if (phase != PHASE_IDLE && phase != PHASE_CONNECTING && phase != PHASE_CONNECTED) return null
        return OwnerLease(pkg, bootCount, pid, phase, elapsed)
    }

    /**
     * Pure lease check: true only when a different package holds a valid `connecting` or
     * `connected` lease from the **same boot** whose PID is still alive and owned by that package.
     */
    @JvmStatic
    fun isHeldByPeer(
        raw: String?,
        selfPackage: String,
        currentBootCount: Int,
        nowElapsedMs: Long,
        isPeerProcessAlive: (pid: Int, ownerPackage: String) -> Boolean,
    ): Boolean {
        val lease = parseOwnerLease(raw) ?: return false
        if (lease.ownerPackage == selfPackage) return false
        if (lease.phase == PHASE_IDLE) return false
        if (lease.bootCount != currentBootCount) return false
        if (lease.elapsedRealtimeMs > nowElapsedMs + REBOOT_CLOCK_TOLERANCE_MS) return false
        if (lease.phase == PHASE_CONNECTING &&
            nowElapsedMs - lease.elapsedRealtimeMs > CONNECTING_LEASE_TTL_MS
        ) {
            return false
        }
        return isPeerProcessAlive(lease.pid, lease.ownerPackage)
    }

    /** Reads [Settings.Global.BOOT_COUNT] (0 when unavailable). */
    @JvmStatic
    fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    }.getOrDefault(0).coerceAtLeast(0)

    /** Reads [GLOBAL_PROJECTION_OWNER] and checks whether a live peer currently owns the radio/session. */
    @JvmStatic
    fun isPeerHoldingLease(
        context: Context,
        selfPackage: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        isPeerProcessAlive: (pid: Int, ownerPackage: String) -> Boolean = { pid, pkg ->
            isProcessOwnedByPackage(context, pid, pkg)
        },
    ): Boolean {
        val raw = runCatching {
            Settings.Global.getString(context.contentResolver, GLOBAL_PROJECTION_OWNER)
        }.getOrNull()
        return isHeldByPeer(raw, selfPackage, currentBootCount(context), nowElapsedMs, isPeerProcessAlive)
    }

    /** Best-effort write of the current process's projection lease (`WRITE_SECURE_SETTINGS` required). */
    @JvmStatic
    fun writeOwnerLease(
        context: Context,
        ownerPackage: String,
        phase: String,
        pid: Int = Process.myPid(),
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        bootCount: Int = currentBootCount(context),
    ): Boolean = runCatching {
        val value = if (phase == PHASE_IDLE) {
            ""
        } else {
            OwnerLease(ownerPackage, bootCount, pid, phase, elapsedRealtimeMs).encode()
        }
        Settings.Global.putString(context.contentResolver, GLOBAL_PROJECTION_OWNER, value)
    }.getOrDefault(false)

    /**
     * Clears [GLOBAL_PROJECTION_OWNER] only when it is currently non-empty and belongs to
     * [ownerPackage] (or is unparseable junk). Short-circuits when already empty to avoid
     * spurious writes and narrow cross-process races.
     */
    @JvmStatic
    fun clearOwnerLeaseIfOwned(context: Context, ownerPackage: String): Boolean = runCatching {
        val raw = Settings.Global.getString(context.contentResolver, GLOBAL_PROJECTION_OWNER)
        if (raw.isNullOrEmpty()) return@runCatching false
        val current = parseOwnerLease(raw)
        if (current != null && current.ownerPackage != ownerPackage) return@runCatching false
        Settings.Global.putString(context.contentResolver, GLOBAL_PROJECTION_OWNER, "")
    }.getOrDefault(false)

    /**
     * Requests a clean silent disconnect from the peer projection app when the driver explicitly
     * switches phones. Sets [EXTRA_SILENT_YIELD] so the peer stays in the background.
     */
    @JvmStatic
    fun requestPeerDisconnect(context: Context, targetPackage: String) {
        val action = when (targetPackage) {
            PACKAGE_CARPLAY -> ACTION_CARPLAY_USER_DISCONNECT
            PACKAGE_ANDROID_AUTO -> ACTION_AA_USER_DISCONNECT
            else -> return
        }
        // Target package is pinned explicitly and the target receiver enforces its signature
        // permission on the sender (avoiding receiverPermission rejections on older peer builds).
        runCatching {
            context.applicationContext.sendBroadcast(
                Intent(action)
                    .setPackage(targetPackage)
                    .putExtra(EXTRA_SILENT_YIELD, true),
            )
        }
    }

    /**
     * Verifies that [pid] is currently running AND belongs to [expectedPackage] so PID recycling
     * after a crash or reboot can never deadlock projection.
     */
    @JvmStatic
    fun isProcessOwnedByPackage(context: Context, pid: Int, expectedPackage: String): Boolean {
        if (pid <= 0 || expectedPackage.isBlank()) return false
        if (pid == Process.myPid() && context.packageName == expectedPackage) return true
        val am = runCatching {
            context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }.getOrNull()
        val running = runCatching { am?.runningAppProcesses }.getOrNull()
        if (running != null && running.any { proc ->
                proc.pid == pid && (
                    proc.processName == expectedPackage ||
                        proc.processName?.startsWith("$expectedPackage:") == true ||
                        proc.pkgList?.contains(expectedPackage) == true
                    )
            }
        ) {
            return true
        }
        // Fallback for head-unit system processes if ActivityManager filters runningAppProcesses:
        // verify /proc/<pid>/cmdline actually matches expectedPackage (never mere /proc/<pid> existence).
        val cmdline = runCatching {
            val file = File("/proc/$pid/cmdline")
            if (!file.isFile) return@runCatching null
            file.readBytes()
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
                .trim()
        }.getOrNull() ?: return false
        return cmdline == expectedPackage || cmdline.startsWith("$expectedPackage:")
    }
}
