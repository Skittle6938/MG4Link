package com.andrerinas.openheadunit.aap

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioManager
import com.andrerinas.openheadunit.connection.carkey.CarKeyBroadcastReceiver
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.evsuite.hardware.saic.SaicMediaPlayer

/**
 * Keeps MG4Link out of the way of the car's own AllGo Apple CarPlay stack.
 *
 * On the MG4, Android Auto (`com.allgo.app.androidauto`) and Apple CarPlay
 * (`com.allgo.carplay.service`) are separate system apps coordinated by `com.allgo.rui`.
 * While an iPhone is projecting via CarPlay, MG4Link must not claim USB attaches, poke or
 * hijack Bluetooth links, spin up SoftAP, swallow media buttons, or kill `com.allgo.rui`
 * after an OTA update.
 */
object CarPlayCoexistence {

    /** SAIC CarPlay audio source range (`CAR_SOURCE_TYPE_CP_MEDIA..CP_ALERT`). */
    const val SRC_CARPLAY_MIN = SaicCarAudioSource.SRC_CARPLAY // 50
    const val SRC_CARPLAY_MAX = 56

    /** Diagnostic signal returned when MG4Play (`com.allgo.carplay.service`) holds the shared projection lease. */
    const val REASON_PEER_LEASE = "peer_lease"

    /** How long an explicit user "Connect phone" tap overrides CarPlay hold if no AA session lands. */
    const val MANUAL_OVERRIDE_WINDOW_MS = 90_000L

    /** OEM AllGo packages present on MG4 head units, where the car already owns HFP. */
    private val OEM_CAR_STACK_PACKAGES = listOf(
        "com.allgo.rui",
        ProjectionCoexistenceContract.PACKAGE_CARPLAY,
    )

    /** Test hook for Robolectric tests to simulate an active CarPlay session deterministically. */
    @Volatile
    @JvmField
    internal var activeOverride: ((Context) -> Boolean)? = null

    /** Test hook for Robolectric tests to simulate the current car media source deterministically. */
    @Volatile
    @JvmField
    internal var mediaKeySourceOverride: ((Context) -> Int?)? = null

    /**
     * Last SAIC `MediaService` source polled off the main thread (`Dispatchers.IO`).
     * Reading this cache from BroadcastReceivers / main thread avoids synchronous Binder IPC.
     */
    @Volatile
    internal var cachedSaicMediaSource: Int? = null

    /** Refreshes [cachedSaicMediaSource] on a background thread; safe no-op if MediaService is absent. */
    fun refreshSaicMediaSourceOnIo() {
        cachedSaicMediaSource = runCatching { SaicMediaPlayer.currentSourceOrNull() }.getOrNull()
    }

    /**
     * True when the MG4 USB gadget property reports an active OEM wired CarPlay session.
     *
     * Across all MG4 firmwares (`carplay.rc` / `DeviceManagerService`), wired CarPlay switches
     * `sys.usb.config` to `carplay_allgo` when the iPhone role-switches the port to USB device
     * mode, and resets it to `host` on disconnect. An iPhone merely charging on the non-CarPlay
     * port never flips `sys.usb.config`.
     *
     * Note: `allgo.usb.interface` MUST NOT be treated as a CarPlay-active indicator on its own.
     * Stock `com.allgo.carplay.service` (`CarPlayAppFocusManager` `CarPowerStateListener`)
     * unconditionally sets `allgo.usb.interface=up` on every car power-ON transition (even with
     * no iPhone or USB device connected) and leaves it `up` until IGN OFF (#130).
     */
    @JvmStatic
    fun isCarPlayUsbState(usbConfig: String?, @Suppress("UNUSED_PARAMETER") allgoUsbInterface: String?): Boolean {
        val cfg = usbConfig?.trim().orEmpty()
        return cfg.contains("carplay", ignoreCase = true)
    }

    /**
     * True only when the *current* active car audio focus source is in SAIC's CarPlay range
     * (`50..56`, covering media, Siri/VR, guidance, and calls). Never pass `getLastSource()` or
     * a sticky MediaService source here — those can remain at `50` after unplugging an iPhone.
     */
    @JvmStatic
    fun isCarPlayAudioSource(currentSource: Int?): Boolean =
        currentSource != null && currentSource in SRC_CARPLAY_MIN..SRC_CARPLAY_MAX

    /**
     * Pure decision returning the exact diagnostic signal that triggered CarPlay active state,
     * or `null` when CarPlay is inactive.
     */
    @JvmStatic
    @JvmOverloads
    fun activeReasonForState(
        usbConfig: String?,
        allgoUsbInterface: String?,
        currentAudioSource: Int?,
        peerCarPlayLeaseActive: Boolean = false,
    ): String? {
        if (peerCarPlayLeaseActive) return REASON_PEER_LEASE
        if (isCarPlayUsbState(usbConfig, allgoUsbInterface)) {
            return "usb_config=${usbConfig?.trim().orEmpty()}"
        }
        if (isCarPlayAudioSource(currentAudioSource)) {
            return "audio_source=$currentAudioSource"
        }
        return null
    }

    /**
     * Whether MG4Link may disable the shared SoftAP when pausing for an active CarPlay signal.
     *
     * Stock wired OEM CarPlay (`usb_config=...`, `audio_source=...`) uses USB and does not need
     * the SoftAP, so MG4Link can safely turn off an access point it started. MG4Play
     * (`peer_lease`) shares the same SoftAP for Wireless CarPlay, so MG4Link must only stop its
     * credentials watcher and leave the SoftAP radio intact.
     */
    @JvmStatic
    fun shouldDisableSoftApForCarPlaySignal(activeSignal: String?): Boolean =
        activeSignal != null && activeSignal != REASON_PEER_LEASE

    /**
     * Pure gate for delayed Wi-Fi station restore (`scheduleStationRestore`): never disable the
     * SoftAP or re-enable `wlan0` while an AA session is busy, a remembered Android phone is
     * linked, CarPlay holds the radio, or MG4Link is silently yielding the SoftAP to a peer app.
     */
    @JvmStatic
    fun shouldRunStationRestore(
        commBusy: Boolean,
        rememberedPhoneLinked: Boolean,
        carPlayHeld: Boolean,
        silentYield: Boolean = false,
    ): Boolean = !commBusy && !rememberedPhoneLinked && !carPlayHeld && !silentYield

    /**
     * Pure gate for SoftAP teardown / restart / station restore in `AapService` (`onDisconnected`,
     * `initWifiMode`, `onDestroy`): leave the SoftAP and `wlan0` untouched whenever CarPlay holds
     * or MG4Link is silently yielding to a peer projection app.
     */
    @JvmStatic
    fun shouldTearDownHotspot(carPlayHeld: Boolean, silentYield: Boolean = false): Boolean =
        !carPlayHeld && !silentYield

    /** Decision for `AapService.checkAlreadyConnectedUsb` while CarPlay may be holding the radio. */
    enum class UsbScanAction {
        SKIP_FOR_CARPLAY,
        PROCEED,
        OVERRIDE_CARPLAY_AND_PROCEED,
    }

    /**
     * Pure gate for USB scans in `AapService.checkAlreadyConnectedUsb`:
     * - Passive scans (`force = false`) are skipped while CarPlay holds.
     * - Explicit connects (`force = true`) with a connectable Android/AOA USB device grant a
     *   manual override and ask MG4Play to yield; non-Android / iPhone attaches never override.
     */
    @JvmStatic
    fun usbScanAction(
        force: Boolean,
        carPlayHeld: Boolean,
        hasAndroidUsbDevice: Boolean,
    ): UsbScanAction = when {
        !carPlayHeld -> UsbScanAction.PROCEED
        !force -> UsbScanAction.SKIP_FOR_CARPLAY
        hasAndroidUsbDevice -> UsbScanAction.OVERRIDE_CARPLAY_AND_PROCEED
        else -> UsbScanAction.SKIP_FOR_CARPLAY
    }

    /** Pure decision combining live USB gadget state, current active audio source, and MG4Play peer lease. */
    @JvmStatic
    @JvmOverloads
    fun isActiveState(
        usbConfig: String?,
        allgoUsbInterface: String?,
        currentAudioSource: Int?,
        peerCarPlayLeaseActive: Boolean = false,
    ): Boolean = activeReasonForState(
        usbConfig = usbConfig,
        allgoUsbInterface = allgoUsbInterface,
        currentAudioSource = currentAudioSource,
        peerCarPlayLeaseActive = peerCarPlayLeaseActive,
    ) != null

    /**
     * Pure rule for the bounded manual override when the driver taps Connect during CarPlay:
     * active for the whole AA session once connected, or until [overrideUntilMs] expires.
     */
    @JvmStatic
    fun isManualOverrideActive(
        overrideUntilMs: Long,
        nowMs: Long,
        aaConnected: Boolean,
    ): Boolean = overrideUntilMs > 0L && (aaConnected || nowMs < overrideUntilMs)

    /**
     * Returns the diagnostic signal currently reporting an active CarPlay session (e.g.
     * `peer_lease`, `usb_config=carplay_allgo`, `audio_source=50`), or `null` when inactive.
     * Direct-Boot safe (does not read credential-encrypted SharedPreferences) and avoids
     * blocking `SaicMediaPlayer` Binder calls on the main thread.
     */
    @JvmStatic
    fun activeReason(context: Context): String? {
        activeOverride?.let { return if (it(context)) "test_override" else null }
        if (ProjectionCoexistenceContract.isPeerHoldingLease(
                context,
                ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
            )
        ) {
            return REASON_PEER_LEASE
        }
        val usbConfig = readSystemProperty("sys.usb.config")
        if (isCarPlayUsbState(usbConfig, null)) {
            return "usb_config=${usbConfig?.trim().orEmpty()}"
        }
        val audioSource = currentAudioSourceOnly(context)
        return activeReasonForState(usbConfig, null, audioSource)
    }

    /**
     * True when an OEM Apple CarPlay session is currently running on the head unit.
     * Direct-Boot safe (does not read credential-encrypted SharedPreferences) and avoids
     * blocking `SaicMediaPlayer` Binder calls on the main thread.
     */
    @JvmStatic
    fun isActive(context: Context): Boolean = activeReason(context) != null

    /**
     * Current car media source for deciding whether external `MEDIA_BUTTON` / hardkey events
     * belong to another source (radio, BT, USB, CarPlay). Uses the IO-cached `SaicMediaPlayer`
     * value on SWI68/133/165 (no main-thread Binder IPC) and falls back to `AudioManager` on A9.
     */
    @JvmStatic
    fun currentMediaKeySource(context: Context): Int? {
        mediaKeySourceOverride?.let { return it(context) }
        cachedSaicMediaSource?.let { return it }
        val am = runCatching {
            context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull() ?: return null
        return SaicCarAudioSource.readCurrentSourceType(am) ?: SaicCarAudioSource.readLastSource(am)
    }

    /**
     * Pure rule for static/runtime external key receivers (`CarKeyReceiver`, `mediaButtonReceiver`,
     * `RemoteControlReceiver`): never swallow or forward media keys unless Android Auto is
     * connected and no other car source (CarPlay, radio, BT, USB) currently owns playback.
     */
    @JvmStatic
    fun shouldHandleExternalKey(aaConnected: Boolean, carSource: Int?): Boolean =
        aaConnected && !CarKeyBroadcastReceiver.isOtherSource(carSource)

    /** Pure check for identifying an Apple Bluetooth device by name or cached service UUIDs. */
    @JvmStatic
    fun isAppleBluetoothDevice(name: String?, uuids: Collection<String>): Boolean =
        ProjectionCoexistenceContract.isAppleBluetoothDevice(name, uuids)

    /** Identifies a paired iPhone/iPad so MG4Link never pokes or suppresses its Bluetooth links. */
    @JvmStatic
    @SuppressLint("MissingPermission")
    fun isAppleBluetoothDevice(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        val name = runCatching { device.name }.getOrNull()
        val uuids = runCatching {
            device.uuids?.mapNotNull { it?.uuid?.toString() }.orEmpty()
        }.getOrDefault(emptyList())
        return isAppleBluetoothDevice(name, uuids)
    }

    /**
     * Pure rule for the legacy dummy HFP RFCOMM server in `NativeAaHandshakeManager`.
     * On head units with an OEM car stack (like MG4), the system Bluetooth `HeadsetClientService`
     * already owns `HFP_UUID`; opening a second dummy AT responder risks intercepting an iPhone's
     * or Android phone's hands-free link (with no call audio) and consumes an RFCOMM server slot.
     */
    @JvmStatic
    fun shouldStartDummyHfpServer(oemCarStackPresent: Boolean): Boolean = !oemCarStackPresent

    @JvmStatic
    fun shouldStartDummyHfpServer(context: Context): Boolean =
        shouldStartDummyHfpServer(hasOemCarStack(context))

    @JvmStatic
    fun hasOemCarStack(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        return OEM_CAR_STACK_PACKAGES.any { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }
    }

    private fun currentAudioSourceOnly(context: Context): Int? {
        val am = runCatching {
            context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull() ?: return null
        return SaicCarAudioSource.readCurrentSourceType(am)
    }

    private fun readSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
