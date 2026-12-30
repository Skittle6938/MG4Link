package com.andrerinas.openheadunit.aap

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioManager
import com.andrerinas.openheadunit.connection.carkey.CarKeyBroadcastReceiver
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

    /** How long an explicit user "Connect phone" tap overrides CarPlay hold if no AA session lands. */
    const val MANUAL_OVERRIDE_WINDOW_MS = 90_000L

    /** Known Apple Bluetooth service UUIDs (iAP2, Wireless CarPlay, ANCS, AMS). */
    private val APPLE_BT_UUIDS = setOf(
        "00000000-deca-fade-deca-deafdecacafe", // iAP2
        "ec884348-cd41-40a2-9727-575d50bf1fd3", // Wireless CarPlay
        "7905f431-b5ce-4e99-a40f-4b1e122d00d0", // ANCS
        "89d3502b-0f36-433a-8ef4-c502ad55f8dc", // AMS
    )

    private val APPLE_NAME_REGEX = Regex("(?i)(^|[^a-z])(iphone|ipad)")

    /** OEM AllGo packages present on MG4 head units, where the car already owns HFP. */
    private val OEM_CAR_STACK_PACKAGES = listOf(
        "com.allgo.rui",
        "com.allgo.carplay.service",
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
     * True when the MG4 USB gadget properties report an active OEM CarPlay session.
     *
     * Across all MG4 firmwares (`carplay.rc` / `DeviceManagerService`), wired CarPlay switches
     * `sys.usb.config` to `carplay_allgo` and `allgo.usb.interface` to `setup` -> `up`, and
     * resets them to `host` / `down` on disconnect. An iPhone merely charging on the non-CarPlay
     * port never flips these properties.
     */
    @JvmStatic
    fun isCarPlayUsbState(usbConfig: String?, allgoUsbInterface: String?): Boolean {
        val cfg = usbConfig?.trim().orEmpty()
        if (cfg.contains("carplay", ignoreCase = true)) return true
        val iface = allgoUsbInterface?.trim().orEmpty()
        return iface.equals("up", ignoreCase = true) || iface.equals("setup", ignoreCase = true)
    }

    /**
     * True only when the *current* active car audio focus source is in SAIC's CarPlay range
     * (`50..56`, covering media, Siri/VR, guidance, and calls). Never pass `getLastSource()` or
     * a sticky MediaService source here — those can remain at `50` after unplugging an iPhone.
     */
    @JvmStatic
    fun isCarPlayAudioSource(currentSource: Int?): Boolean =
        currentSource != null && currentSource in SRC_CARPLAY_MIN..SRC_CARPLAY_MAX

    /** Pure decision combining the live USB gadget state and current active audio focus source. */
    @JvmStatic
    fun isActiveState(
        usbConfig: String?,
        allgoUsbInterface: String?,
        currentAudioSource: Int?,
    ): Boolean = isCarPlayUsbState(usbConfig, allgoUsbInterface) ||
        isCarPlayAudioSource(currentAudioSource)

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
     * True when an OEM Apple CarPlay session is currently running on the head unit.
     * Direct-Boot safe (does not read credential-encrypted SharedPreferences) and avoids
     * blocking `SaicMediaPlayer` Binder calls on the main thread.
     */
    @JvmStatic
    fun isActive(context: Context): Boolean {
        activeOverride?.let { return it(context) }
        val usbConfig = readSystemProperty("sys.usb.config")
        val usbInterface = readSystemProperty("allgo.usb.interface")
        if (isCarPlayUsbState(usbConfig, usbInterface)) return true
        val audioSource = currentAudioSourceOnly(context)
        return isActiveState(usbConfig, usbInterface, audioSource)
    }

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
    fun isAppleBluetoothDevice(name: String?, uuids: Collection<String>): Boolean {
        if (uuids.any { it.trim().lowercase() in APPLE_BT_UUIDS }) return true
        val cleanName = name?.trim().orEmpty()
        return cleanName.isNotEmpty() && APPLE_NAME_REGEX.containsMatchIn(cleanName)
    }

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
