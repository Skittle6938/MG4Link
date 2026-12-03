package com.andrerinas.openheadunit.utils

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import com.andrerinas.openheadunit.aap.MediaKeyRoutingPolicy
import com.andrerinas.openheadunit.aap.VideoFaultInjector
import com.andrerinas.openheadunit.decoder.DeviceMemoryProfile
import com.andrerinas.openheadunit.aap.PlaybackFocusPolicy
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.app.UsbAttachedActivity
import com.andrerinas.openheadunit.connection.UsbDeviceCompat

/**
 * The app's settings. [store] replaces where they are kept: the settings screen reads and changes a
 * phone's own settings through it (#90, PhoneProfiles.settingsOf).
 */
class Settings(private val context: Context, private val store: SharedPreferences? = null) {

    // Do not cache a failed open: Direct Boot can create Settings before unlock, and a
    // one-shot null would keep failing after the user unlocks for the rest of the process.
    private val prefs: SharedPreferences
        get() {
            store?.let { return it }
            try {
                return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "SharedPreferences in credential encrypted storage are not available until after user is unlocked",
                    e
                )
            }
        }

    /**
     * Every setting back to its default ("Reset settings" in About). What is not a choice stays:
     * the phones and devices already set up, the first-run steps, what was learned or measured on
     * this car, and the ABRP token and key. Returns how many settings were cleared.
     */
    fun resetToDefaults(): Int {
        val editor = prefs.edit()
        val cleared = prefs.all.keys.filter { !SettingsReset.keeps(it) }
        cleared.forEach { editor.remove(it) }
        editor.apply()
        return cleared.size
    }

    fun isConnectingDevice(deviceCompat: UsbDeviceCompat): Boolean {
        val allowDevices = prefs.getStringSet("allow-devices", null) ?: return false
        return allowDevices.contains(deviceCompat.uniqueName)
    }

    var allowedDevices: Set<String>
        get() = prefs.getStringSet("allow-devices", HashSet<String>())!!
        set(devices) {
            prefs.edit().putStringSet("allow-devices", devices).apply()
        }

    var bluetoothAddress: String
        get() = prefs.getString("bt-address", "")!!
        set(value) = prefs.edit().putString("bt-address", value).apply()

    /** A real position is known for sunset/sunrise: a fixed one, or one the car's GPS gave. */
    val hasSunriseLocation: Boolean
        get() = useFixedSunriseLocation || prefs.contains("last-loc-latitude")

    var lastKnownLocation: Location
        get() {
            val latitudeBits = prefs.getLong("last-loc-latitude", (32.0864169).toRawBits())
            val longitudeBits = prefs.getLong("last-loc-longitude", (34.7557871).toRawBits())

            val location = Location("")
            location.latitude = java.lang.Double.longBitsToDouble(latitudeBits)
            location.longitude = java.lang.Double.longBitsToDouble(longitudeBits)
            return location
        }
        set(location) {
            prefs.edit()
                .putLong("last-loc-latitude", location.latitude.toRawBits())
                .putLong("last-loc-longitude", location.longitude.toRawBits())
                .apply()
        }

    var resolutionId: Int
        // Default 1080p — Auto has been unreliable on MG4 wireless; new installs start here.
        get() = prefs.getInt("resolutionId", Resolution._1920x1080.id)
        set(value) = prefs.edit().putInt("resolutionId", value).apply()

    /** USB devices that sent no picture at 1080p and are asked for 720p (#31), by "Manufacturer Product". */
    var usb720pDevices: Set<String>
        get() = prefs.getStringSet("usb-720p-devices", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("usb-720p-devices", HashSet(value)).apply()

    // Flag to determine if the projection should stretch and ignore aspect ratio to fill the screen.
    // Key renamed so upgrades reset to off (letterbox) instead of keeping the old default-on.
    var stretchToFill: Boolean
        get() = prefs.getBoolean(KEY_STRETCH_TO_FILL, false)
        set(value) { prefs.edit().putBoolean(KEY_STRETCH_TO_FILL, value).apply() }

    // Forced scale for older devices (SurfaceView fix)
    var forcedScale: Boolean
        get() = prefs.getBoolean("forced_scale", false)
        set(value) { prefs.edit().putBoolean("forced_scale", value).apply() }

    // HUD Mode (Horizontal flip for windshield reflection)
    var hudMirroring: Boolean
        get() = prefs.getBoolean("hud_mirroring", false)
        set(value) { prefs.edit().putBoolean("hud_mirroring", value).apply() }

    var useMeasuredTouchSurface: Boolean
        get() = prefs.getBoolean("use_measured_touch_surface", true)
        set(value) { prefs.edit().putBoolean("use_measured_touch_surface", value).apply() }

    // UI Scale percentage for Home
    var uiScaleHomePercent: Int
        get() = prefs.getInt("ui-scale-home-percent", 100)
        set(value) { prefs.edit().putInt("ui-scale-home-percent", value).apply() }

    // UI Scale percentage for Settings
    var uiScaleSettingsPercent: Int
        get() = prefs.getInt("ui-scale-settings-percent", 100)
        set(value) { prefs.edit().putInt("ui-scale-settings-percent", value).apply() }

    var micSampleRate: Int
        get() = prefs.getInt("mic-sample-rate", 16000)
        set(sampleRate) {
            prefs.edit().putInt("mic-sample-rate", sampleRate).apply()
        }

    var useGpsForNavigation: Boolean
        get() = prefs.getBoolean("gps-navigation", true)
        set(value) {
            prefs.edit().putBoolean("gps-navigation", value).apply()
        }

    var showNavigationNotifications: Boolean
        get() = prefs.getBoolean("show-navigation-notifications", false)
        set(value) {
            prefs.edit().putBoolean("show-navigation-notifications", value).apply()
        }

    /**
     * Mirror phone now-playing (title, artist, duration, art) in the system media session —
     * same “AA is publishing” surface Allgo shows on the car media card. Key bumped so
     * upgrades default ON.
     */
    var syncMediaSessionWithAaMetadata: Boolean
        get() = prefs.getBoolean(KEY_SYNC_MEDIA_SESSION_AA_METADATA, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SYNC_MEDIA_SESSION_AA_METADATA, value).apply()
        }

    var nightMode: NightMode
        get() {
            val value = prefs.getInt("night-mode", 0)
            val mode = NightMode.fromInt(value)
            return mode!!
        }
        set(nightMode) {
            prefs.edit().putInt("night-mode", nightMode.value).apply()
        }

    var nightModeThresholdLux: Int
        get() = prefs.getInt("night-mode-threshold-lux", 100)
        set(value) {
            prefs.edit().putInt("night-mode-threshold-lux", value).apply()
        }

    var nightModeThresholdBrightness: Int
        get() = prefs.getInt("night-mode-threshold-brightness", 100)
        set(value) {
            prefs.edit().putInt("night-mode-threshold-brightness", value).apply()
        }

    var keyCodes: MutableMap<Int, Int>
        get() {
            val set = prefs.getStringSet("key-codes", mutableSetOf())!!
            val map = mutableMapOf<Int, Int>()
            set.forEach {
                val codes = it.split("-")
                map[codes[0].toInt()] = codes[1].toInt()
            }
            return map
        }
        set(codesMap) {
            val list: List<String> = codesMap.map { "${it.key}-${it.value}" }
            prefs.edit().putStringSet("key-codes", list.toSet()).apply()
        }

    var exporterLogLevel: LogExporter.LogLevel
        // Default Info while this fork is in beta, written to a file in Downloads (see the
        // log source / location / capture defaults below), so a lost-audio drive can be read back.
        // Key renamed (v3) so existing installs pick it up without a prefs migration.
        get() = LogExporter.LogLevel.entries.getOrElse(
            prefs.getInt(KEY_LOG_LEVEL, LogExporter.LogLevel.INFO.ordinal)
        ) { LogExporter.LogLevel.INFO }
        set(value) { prefs.edit().putInt(KEY_LOG_LEVEL, value.ordinal).apply() }

    enum class LogSource {
        LOGCAT,
        APPLOG_FILE
    }

    enum class LogLocation {
        DEFAULT,
        DOWNLOADS
    }

    var logSource: LogSource
        get() = LogSource.entries.getOrElse(prefs.getInt(KEY_LOG_SOURCE, LogSource.APPLOG_FILE.ordinal)) { LogSource.APPLOG_FILE }
        set(value) { prefs.edit().putInt(KEY_LOG_SOURCE, value.ordinal).apply() }

    var logLocation: LogLocation
        get() = LogLocation.entries.getOrElse(prefs.getInt(KEY_LOG_LOCATION, LogLocation.DOWNLOADS.ordinal)) { LogLocation.DOWNLOADS }
        set(value) { prefs.edit().putInt(KEY_LOG_LOCATION, value.ordinal).apply() }

    /**
     * Logs are written only when the driver switches them on (Settings > About): off by default,
     * so the head unit's storage is not written all day and nothing personal is kept on it.
     * New key: installs that had the old always-on default start with logs off.
     */
    var exporterCaptureEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOG_CAPTURE_ENABLED_V2, true)
        set(value) { prefs.edit().putBoolean(KEY_LOG_CAPTURE_ENABLED_V2, value).apply() }
    val logLevel: Int get() = exporterLogLevel.logLevel

    var viewMode: ViewMode
        get() {
            // Key renamed so upgrades drop the old TextureView/60fps-era choice and pick AllGo defaults.
            val stored = if (prefs.contains(KEY_VIEW_MODE)) prefs.getInt(KEY_VIEW_MODE, -1) else null
            val value = com.andrerinas.openheadunit.view.ProjectionRendererPolicy.resolve(stored, Build.MODEL)
            return ViewMode.fromInt(value) ?: ViewMode.SURFACE
        }
        set(viewMode) {
            prefs.edit().putInt(KEY_VIEW_MODE, viewMode.value).apply()
        }

    var screenOrientation: ScreenOrientation
        get() {
            val value = prefs.getInt(KEY_SCREEN_ORIENTATION, 0)
            return ScreenOrientation.fromInt(value) ?: ScreenOrientation.SYSTEM
        }
        set(orientation) {
            prefs.edit().putInt(KEY_SCREEN_ORIENTATION, orientation.value).apply()
        }

    var dpiPixelDensity: Int
        get() = prefs.getInt(KEY_DPI_PIXEL_DENSITY, 0) // Default 0 for Auto → AllGo densities per res
        set(value) {
            prefs.edit().putInt(KEY_DPI_PIXEL_DENSITY, value).apply()
        }

    var pixelAspectRatioE4: Int
        get() = prefs.getInt("pixel-aspect-ratio-e4", 10000) // Default 10000 = 1.0 (square pixels)
        set(value) {
            prefs.edit().putInt("pixel-aspect-ratio-e4", value).apply()
        }

    var staticBSSID: String?
        get() = try { prefs.getString("static-bssid", "0") } catch (e: Exception) { "0" } // Default 0 for Auto
        set(value) {
            prefs.edit().putString("static-bssid", value).apply()
        }

    var fakeSpeed: Boolean
        get() = prefs.getBoolean("fake_speed", true)
        set(value) {
            prefs.edit().putBoolean("fake_speed", value).apply()
        }

    /** Switch the car's Wi-Fi client on during a USB session, so it joins known networks. */
    var usbWifiClient: Boolean
        get() = prefs.getBoolean("usb-wifi-client", true)
        set(value) { prefs.edit().putBoolean("usb-wifi-client", value).apply() }

    /**
     * How long wireless Android Auto must stay down before the car's Wi-Fi client, switched off
     * for the session, comes back: long enough to ride out a quick reconnection.
     */
    var stationRestoreDelaySeconds: Int
        get() = prefs.getInt("station-restore-delay-s", 10).coerceIn(10, 300)
        set(value) { prefs.edit().putInt("station-restore-delay-s", value.coerceIn(10, 300)).apply() }

    /**
     * Advanced (#17): how long after DiAuto starts the remembered phone is first called over
     * Bluetooth when it is not linked yet. 15 s leaves a car that reconnects the phone by itself
     * time to do it first; cars that never do (many SWI68) can call at once.
     */
    var firstPhoneCallDelaySeconds: Int
        get() = prefs.getInt("first-phone-call-delay-s", 15).coerceIn(0, 60)
        set(value) { prefs.edit().putInt("first-phone-call-delay-s", value.coerceIn(0, 60)).apply() }

    /**
     * Hold the wireless handshake until the car has finished (re)connecting the phone over
     * Bluetooth, up to 5 s (#36). On by default.
     */
    /**
     * Wireless Android Auto adapter: hold the car's own Bluetooth back at start so the adapter
     * reaches the phone first (#64). Experimental, off by default.
     */
    var dongleBluetoothGuard: Boolean
        get() = prefs.getBoolean("dongle-bt-guard", false)
        set(value) { prefs.edit().putBoolean("dongle-bt-guard", value).apply() }

    /** Experimental: the track playing over Android Auto in the instrument cluster's media page (#76). */
    var clusterMedia: Boolean
        get() = prefs.getBoolean("cluster-media", false)
        set(value) { prefs.edit().putBoolean("cluster-media", value).apply() }

    /** Experimental: keep the car's Wi-Fi client on, the hotspot on its channel (SharedRadioPolicy). */
    var keepCarWifi: Boolean
        get() = prefs.getBoolean("keep-car-wifi", false)
        set(value) { prefs.edit().putBoolean("keep-car-wifi", value).apply() }

    /** How long [dongleBluetoothGuard] holds the car's Bluetooth back after a start, seconds. */
    var dongleWaitSeconds: Int
        get() = prefs.getInt("dongle-wait-s", 180).coerceIn(30, 600)
        set(value) { prefs.edit().putInt("dongle-wait-s", value.coerceIn(30, 600)).apply() }

    var waitForBluetoothLinks: Boolean
        get() = prefs.getBoolean("wait-bt-links", true)
        set(value) { prefs.edit().putBoolean("wait-bt-links", value).apply() }

    /** Live telemetry to ABRP over the car's T-box (vehicle/AbrpUploader). Off by default. */
    var abrpEnabled: Boolean
        get() = prefs.getBoolean("abrp-enabled", false)
        set(value) { prefs.edit().putBoolean("abrp-enabled", value).apply() }

    /** The token ABRP gives for this car (ABRP app: car settings, Live data, Generic). */
    var abrpToken: String
        get() = prefs.getString("abrp-token", "") ?: ""
        set(value) { prefs.edit().putString("abrp-token", value.trim()).apply() }

    /**
     * The telemetry API key identifying DiAuto to ABRP. Empty here means DiAuto's own key
     * ([ABRP_DEFAULT_API_KEY]); a user may set another one.
     */
    var abrpApiKey: String
        get() = (prefs.getString("abrp-api-key", "") ?: "").ifBlank { ABRP_DEFAULT_API_KEY }
        set(value) { prefs.edit().putString("abrp-api-key", value.trim()).apply() }


    /** Shows the button that records a chosen trip for tuning the Maps model (vehicle/TripRecorder). */
    var tripRecording: Boolean
        get() = prefs.getBoolean("trip-recording", false)
        set(value) { prefs.edit().putBoolean("trip-recording", value).apply() }

    /**
     * Live figures of the Maps energy model over the projection (vehicle/MapsModelTrip): a test aid
     * that only the test mode showed, off since the test mode left Settings (2 Dec 2026).
     */
    val mapsModelOverlay: Boolean get() = false

    /**
     * Extra map (#77): Android Auto also sends the reduced map it draws for instrument clusters,
     * shown where [mapTarget] says. On by default.
     */
    var extraMap: Boolean
        get() = prefs.getBoolean("extra-map", true)
        set(value) { prefs.edit().putBoolean("extra-map", value).putInt("cluster-refusals", 0).apply() }

    /**
     * Where the extra map shows: [MAP_TARGET_CLUSTER] on the instrument cluster's navigation page,
     * [MAP_TARGET_DASH] in the tile MG4 Dash lends. By default the tile on SWI69, whose cluster has
     * no navigation page, and the cluster elsewhere.
     */
    var mapTarget: Int
        get() = prefs.getInt("map-target", defaultMapTarget())
        set(value) { prefs.edit().putInt("map-target", value).putInt("cluster-refusals", 0).apply() }

    /** Size of the tile last lent ([com.andrerinas.openheadunit.aap.ProjectionTileService]), 0 when none. */
    var tileWidth: Int
        get() = prefs.getInt("tile-width", 0)
        set(value) { prefs.edit().putInt("tile-width", value).apply() }
    var tileHeight: Int
        get() = prefs.getInt("tile-height", 0)
        set(value) { prefs.edit().putInt("tile-height", value).apply() }

    /** Sessions in a row the phone dropped right after the cluster display was declared; counted
     *  per declared shape, so a new tile size or a new build's geometry tries again. */
    var clusterRefusals: Int
        get() = if (prefs.getString("cluster-refusals-layout", null) == extraMapLayout.toString()) prefs.getInt("cluster-refusals", 0) else 0
        set(value) { prefs.edit().putInt("cluster-refusals", value).putString("cluster-refusals-layout", extraMapLayout.toString()).apply() }

    /** Theme of the map in MG4 Dash's tile: [MAP_THEME_AUTO] follows night mode, the phone switching by itself. */
    var mapTheme: Int
        get() = prefs.getInt("map-theme", MAP_THEME_AUTO)
        set(value) { prefs.edit().putInt("map-theme", value).apply() }

    /** Declare the cluster display: the extra map is on, has somewhere to show, and was not refused. */
    val extraMapDeclared: Boolean
        get() = extraMap && !com.andrerinas.openheadunit.aap.ClusterRefusals.stopsDeclaring(clusterRefusals, mapTarget) &&
            (mapTarget == MAP_TARGET_CLUSTER || (tileWidth > 0 && tileHeight > 0))

    /** The declared size: the tile's exact size, or the cluster's free square. */
    val extraMapLayout: com.andrerinas.openheadunit.aap.ClusterGeometry.Layout
        get() = if (mapTarget == MAP_TARGET_DASH) com.andrerinas.openheadunit.aap.ClusterGeometry.forTile(tileWidth, tileHeight)
        else com.andrerinas.openheadunit.aap.ClusterGeometry.forTile(
            com.andrerinas.openheadunit.hud.ClusterMediaPolicy.MAX_SIDE, com.andrerinas.openheadunit.hud.ClusterMediaPolicy.MAX_SIDE)

    private fun defaultMapTarget(): Int =
        if (runCatching { com.evsuite.hardware.FirmwareInfo.getGeneration() }.getOrNull() == com.evsuite.hardware.FirmwareInfo.Gen.SWI69)
            MAP_TARGET_DASH else MAP_TARGET_CLUSTER

    /**
     * The density the extra map is declared at on the instrument cluster (#86), in dpi: 100 by
     * default (see ClusterSinkProbe.MAP_DENSITIES). From the next connection.
     */
    var clusterMapDpi: Int
        get() = mapDpi("cluster-map-dpi", legacyPercent("cluster-map-percent") ?: legacyClusterPercent(),
            com.andrerinas.openheadunit.aap.ClusterSinkProbe.DEFAULT_CLUSTER_DENSITY)
        set(value) = setMapDpi("cluster-map-dpi", value)

    /** The density the extra map is declared at in another app's tile (#86), in dpi: 160 by default. */
    var tileMapDpi: Int
        get() = mapDpi("tile-map-dpi", legacyPercent("tile-map-percent"),
            com.andrerinas.openheadunit.aap.ClusterSinkProbe.DEFAULT_TILE_DENSITY)
        set(value) = setMapDpi("tile-map-dpi", value)

    /** The extra map's density where it goes now, the cluster or an app's tile. */
    val extraMapDpi: Int
        get() = if (mapTarget == MAP_TARGET_CLUSTER) clusterMapDpi else tileMapDpi

    /** The density kept under [key], else the one nearest to a size kept in percent before, else [default]. */
    private fun mapDpi(key: String, legacyPercent: Int?, default: Int): Int {
        prefs.getInt(key, 0).takeIf { it in com.andrerinas.openheadunit.aap.ClusterSinkProbe.MAP_DENSITIES }?.let { return it }
        return legacyPercent?.let { com.andrerinas.openheadunit.aap.ClusterSinkProbe.densityOfPercent(it) } ?: default
    }

    private fun setMapDpi(key: String, value: Int) {
        if (value !in com.andrerinas.openheadunit.aap.ClusterSinkProbe.MAP_DENSITIES) return
        // A new density is tried afresh even if the phone refused the last one twice.
        prefs.edit().putInt(key, value).putInt("cluster-refusals", 0).apply()
    }

    /** 2.2.8-beta16 to beta20 kept the sizes in percent: 35, 50, 65, 75, 85, 100, 125 or 150. */
    private fun legacyPercent(key: String): Int? =
        prefs.getInt(key, 0).takeIf { it in listOf(35, 50, 65, 75, 85, 100, 125, 150) }

    /** 2.2.8-beta15 kept the cluster's size as a position in 100, 85, 75 and 65 %. */
    private fun legacyClusterPercent(): Int? =
        if (prefs.contains("cluster-map-scale")) listOf(100, 85, 75, 65).getOrNull(prefs.getInt("cluster-map-scale", -1)) else null

    /** Settings shows its advanced options on every page (the switch under the tabs); off by default. */
    var showAdvancedSettings: Boolean
        get() = prefs.getBoolean("settings-show-advanced", false)
        set(value) { prefs.edit().putBoolean("settings-show-advanced", value).apply() }

    /** Display and connection settings kept for each phone (#90); off by default, the car's settings for every phone. */
    var phoneProfiles: Boolean
        get() = prefs.getBoolean(KEY_PHONE_PROFILES, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PHONE_PROFILES, value).apply()
            PhoneProfiles.optionChanged(context, value)
            // A phone's own Start with the car counts only with the option on.
            syncAutoStartOnBootToDeviceStorage(context, startsWithCar(context))
        }

    /** The cluster map's edges fade into the cluster's black (#86); on by default. */
    var clusterEdgeFade: Boolean
        get() = clusterFadePx > 0
        set(value) { clusterFadePx = if (value) com.andrerinas.openheadunit.aap.ClusterVideo.CLUSTER_FADE.toInt() else 0 }

    /**
     * How far the cluster map's edges fade out, in the 260 px map's pixels; 0 for none (#86). One of
     * [com.andrerinas.openheadunit.aap.ClusterVideo.FADE_SIZES]. Before, an on/off option: off is 0.
     */
    /** The cluster map's corner radius, in the 260 px map's pixels; 12 by default (#86, being chosen). */
    var clusterCornerPx: Int
        get() = prefs.getInt("cluster-corner-px", com.andrerinas.openheadunit.aap.ClusterVideo.CLUSTER_CORNER.toInt())
        set(value) { prefs.edit().putInt("cluster-corner-px", value).apply() }

    var clusterFadePx: Int
        get() = if (prefs.contains("cluster-edge-fade-px")) prefs.getInt("cluster-edge-fade-px", 14)
            else if (prefs.getBoolean("cluster-edge-fade", true)) com.andrerinas.openheadunit.aap.ClusterVideo.CLUSTER_FADE.toInt() else 0
        set(value) { prefs.edit().putInt("cluster-edge-fade-px", value).apply() }

    /** MG4Link's battery-at-arrival estimate over the cluster map (#86); off by default. */
    var clusterArrivalBattery: Boolean
        get() = prefs.getBoolean("cluster-arrival-battery", false)
        set(value) { prefs.edit().putBoolean("cluster-arrival-battery", value).apply() }

    /**
     * Declares a cluster video sink and logs what the phone does with it (#77, aap/ClusterSinkProbe):
     * a probe that only the test mode showed, off since the test mode left Settings (2 Dec 2026).
     */
    val clusterSinkProbe: Boolean get() = false

    /** The car access point's 5 GHz channel: 0 automatic, or 36, 40, 44, 48 (see WifiChannelPicker). */
    var wifiChannel: Int
        get() = prefs.getInt("wifi-channel", 0).let { if (it in WifiChannelPicker.CHANNELS) it else 0 }
        set(value) { prefs.edit().putInt("wifi-channel", if (value in WifiChannelPicker.CHANNELS) value else 0).apply() }

    /** The channel automatic mode chose last. */
    /** Channel of the network last joined by switching the car's Wi-Fi on during a session, 0 if none. */
    var wifiSharedChannel: Int
        get() = prefs.getInt("wifi-shared-channel", 0)
        set(value) { prefs.edit().putInt("wifi-shared-channel", value).apply() }

    var wifiAutoChannel: Int
        get() = prefs.getInt("wifi-auto-channel", 36).let { if (it in WifiChannelPicker.CHANNELS) it else 36 }
        set(value) { prefs.edit().putInt("wifi-auto-channel", value).apply() }

    /**
     * The guidance voice (prompts, the assistant) asked at 48 kHz, as the car's own Android Auto
     * does, rather than 16 kHz (#85). Setting it forgets what the phone refused, so that switching
     * it off and on tries 48 kHz again.
     */
    var guidanceHighQuality: Boolean
        get() = prefs.getBoolean("guidance-high-quality", true)
        set(value) { prefs.edit().putBoolean("guidance-high-quality", value).putInt("guidance-refusals", 0).apply() }

    /** Sessions in a row the phone ended without opening the 48 kHz guidance channel (GuidanceRate). */
    var guidanceRefusals: Int
        get() = prefs.getInt("guidance-refusals", 0)
        set(value) { prefs.edit().putInt("guidance-refusals", value).apply() }

    /** Clarity equaliser on prompts and the assistant, when they come at 16 kHz. */
    var voiceClarity: Boolean
        get() = prefs.getBoolean("voice-clarity", false)
        set(value) { prefs.edit().putBoolean("voice-clarity", value).apply() }

    /**
     * How the 16 kHz voice is brought to 48 kHz: 0 standard filter, 1 light exciter, 2 strong
     * exciter, 3 Opus neural bandwidth extension (see VoiceUpsampler).
     */
    var voiceEnhancement: Int
        get() = prefs.getInt("voice-enhancement", 3).coerceIn(0, 3)
        set(value) { prefs.edit().putInt("voice-enhancement", value.coerceIn(0, 3)).apply() }

    /** Prompts and the assistant turned down by this many dB (0, 3 or 6) to leave headroom. */
    var voiceHeadroomDb: Int
        get() = prefs.getInt("voice-headroom-db", 6).coerceIn(0, 6)
        set(value) { prefs.edit().putInt("voice-headroom-db", value.coerceIn(0, 6)).apply() }

    /** The first-start tutorial was shown (or skipped). */
    var tutorialShown: Boolean
        get() = prefs.getBoolean("tutorial-shown", false)
        set(value) {
            prefs.edit().putBoolean("tutorial-shown", value).apply()
        }

    var gestureHintShown: Boolean
        get() = prefs.getBoolean("gesture_hint_shown", false)
        set(value) {
            prefs.edit().putBoolean("gesture_hint_shown", value).apply()
        }

    // Custom Insets (Screen Margins)
    var insetLeft: Int
        get() = prefs.getInt("inset-left", 0)
        set(value) { prefs.edit().putInt("inset-left", value).apply() }

    var insetTop: Int
        get() = prefs.getInt("inset-top", 0)
        set(value) { prefs.edit().putInt("inset-top", value).apply() }

    var insetRight: Int
        get() = prefs.getInt("inset-right", 0)
        set(value) { prefs.edit().putInt("inset-right", value).apply() }

    var insetBottom: Int
        get() = prefs.getInt("inset-bottom", 0) // DiLink fullscreen is handled by BydFullscreen (no letterbox inset)
        set(value) { prefs.edit().putInt("inset-bottom", value).apply() }

    // Cached Surface Dimensions (used to avoid mismatch flicker on next start)
    var cachedSurfaceWidth: Int
        get() = prefs.getInt("cached-surface-width", 0)
        set(value) { prefs.edit().putInt("cached-surface-width", value).apply() }

    var cachedSurfaceHeight: Int
        get() = prefs.getInt("cached-surface-height", 0)
        set(value) { prefs.edit().putInt("cached-surface-height", value).apply() }

    var cachedSurfaceSettingsHash: Int
        get() = prefs.getInt("cached-surface-settings-hash", 0)
        set(value) { prefs.edit().putInt("cached-surface-settings-hash", value).apply() }

    // Legacy Margins (can be removed later if unused)
    var marginLeft: Int
        get() = prefs.getInt("margin-left", 0)
        set(value) { prefs.edit().putInt("margin-left", value).apply() }

    var marginTop: Int
        get() = prefs.getInt("margin-top", 0)
        set(value) { prefs.edit().putInt("margin-top", value).apply() }

    var marginRight: Int
        get() = prefs.getInt("margin-right", 0)
        set(value) { prefs.edit().putInt("margin-right", value).apply() }

    var marginBottom: Int
        get() = prefs.getInt("margin-bottom", 0)
        set(value) { prefs.edit().putInt("margin-bottom", value).apply() }

    var fullscreenMode: FullscreenMode
        get() {
            // Migration logic
            if (!prefs.contains("fullscreen-mode") && prefs.contains("start-in-fullscreen-mode")) {
                val old = prefs.getBoolean("start-in-fullscreen-mode", true)
                val migrated = if (old) FullscreenMode.IMMERSIVE else FullscreenMode.NONE
                prefs.edit().putInt("fullscreen-mode", migrated.value).apply()
                return migrated
            }
            // Default: hide the left (nav) bar only — keeps the top status strip on MG4.
            val value = prefs.getInt("fullscreen-mode", FullscreenMode.NAV_ONLY.value)
            return FullscreenMode.fromInt(value) ?: FullscreenMode.NAV_ONLY
        }
        set(value) { prefs.edit().putInt("fullscreen-mode", value.value).apply() }

    @Deprecated("Use fullscreenMode instead")
    var startInFullscreenMode: Boolean
        get() = fullscreenMode != FullscreenMode.NONE
        set(value) { fullscreenMode = if (value) FullscreenMode.IMMERSIVE else FullscreenMode.NONE }

    /**
     * Deliberately corrupts the projected video stream, for testing the reassembler's failure paths.
     *
     * Off, and meant to stay off. The artifact reports this exists for come from units we do not
     * have, and a healthy rig never produces the conditions that cause them - so without this there
     * is no way to show a fix works except to wait for a reporter's next drive. Every injected fault
     * is logged, so a log captured with this left on cannot be mistaken for a log of a real fault.
     */
    var debugVideoFaultInjection: VideoFaultInjector.Mode
        get() {
            if (!com.andrerinas.openheadunit.BuildConfig.DEBUG) return VideoFaultInjector.Mode.OFF
            val value = prefs.getInt("debug-video-fault-injection", VideoFaultInjector.Mode.OFF.value)
            return VideoFaultInjector.Mode.fromInt(value) ?: VideoFaultInjector.Mode.OFF
        }
        set(value) { prefs.edit().putInt("debug-video-fault-injection", value.value).apply() }

    /**
     * Overrides how much memory the video pipeline believes this device has.
     *
     * Null means measure it. Set, it lets a well-provisioned rig run the constrained path, which is
     * otherwise only reachable on hardware we do not have. Stored by name rather than by ordinal so
     * reordering the enum cannot silently change what a stored value means.
     */
    var debugForceMemoryProfile: DeviceMemoryProfile?
        get() = DeviceMemoryProfile.fromName(prefs.getString("debug-force-memory-profile", null))
        set(value) { prefs.edit().putString("debug-force-memory-profile", value?.name).apply() }

    /**
     * Asks the decoder for low-latency mode, through whichever key its vendor understands.
     *
     * Off by default, and it stays off until a log from a real device shows a component accepting the
     * key - which is this project's standing rule about vendor MediaFormat keys, written after
     * KEY_PRIORITY and KEY_OPERATING_RATE were both measured being rejected outright. The configure
     * ladder is what makes turning it on cheap to try: a rejected key now costs one retry instead of
     * the session. See [com.andrerinas.openheadunit.decoder.DecoderConfigLadder].
     */
    /**
     * The 720p and low-latency video options were tried in 2.2.5 betas (#23) and removed: on the
     * MG4, 720p is visibly softer for no measurable gain, and the low-latency key changes nothing.
     * Whoever set them goes back to 1080p without low latency, once.
     */
    fun retireVideoTestOptions() {
        if (prefs.getBoolean("video-test-options-retired", false)) return
        prefs.edit().remove("resolutionId").remove("debug-video-low-latency")
            .putBoolean("video-test-options-retired", true).apply()
    }

    var debugVideoLowLatency: Boolean
        get() = prefs.getBoolean("debug-video-low-latency", false)
        set(value) { prefs.edit().putBoolean("debug-video-low-latency", value).apply() }

    /** One in this many of the targeted messages is faulted. See [debugVideoFaultInjection]. */
    var debugVideoFaultRate: Int
        get() = prefs.getInt("debug-video-fault-rate", VideoFaultInjector.DEFAULT_RATE)
        set(value) {
            prefs.edit()
                .putInt("debug-video-fault-rate", value.coerceIn(VideoFaultInjector.MIN_RATE, VideoFaultInjector.MAX_RATE))
                .apply()
        }

    /**
     * Stop injecting after this many faults, or 0 to keep going for the whole session.
     *
     * What a bounded run buys is the second half of the measurement: a stream that is still being
     * corrupted stays broken no matter what the recovery code does, so only a run that stops can
     * show whether the picture comes back. See [VideoFaultInjector.budget].
     */
    var debugVideoFaultBudget: Int
        get() = prefs.getInt("debug-video-fault-budget", VideoFaultInjector.UNLIMITED_BUDGET)
        set(value) {
            prefs.edit()
                .putInt("debug-video-fault-budget", value.coerceAtLeast(VideoFaultInjector.UNLIMITED_BUDGET))
                .apply()
        }

    var rightHandDrive: Boolean
        get() = prefs.getBoolean("right-hand-drive", false)
        set(value) { prefs.edit().putBoolean("right-hand-drive", value).apply() }

    // Vehicle info settings (sent to phone during Android Auto handshake)
    var vehicleDisplayName: String
        // Cosmetic: the phone shows this in its connection history and on the Android Auto
        // welcome screen. It is not the reported manufacturer, which stays "Google" unless
        // the user picks a real car brand — see the car step in OnboardingActivity.
        get() = prefs.getString("vehicle-display-name", "MG4")!!
        set(value) { prefs.edit().putString("vehicle-display-name", value).apply() }

    var vehicleMake: String
        get() = prefs.getString("vehicle-make", "MG")!!
        set(value) { prefs.edit().putString("vehicle-make", value).apply() }

    var vehicleModel: String
        get() = prefs.getString("vehicle-model", "MG4")!!
        set(value) { prefs.edit().putString("vehicle-model", value).apply() }

    var vehicleYear: String
        get() = prefs.getString("vehicle-year", "2023")!!
        set(value) { prefs.edit().putString("vehicle-year", value).apply() }

    var vehicleId: String
        get() = prefs.getString("vehicle-id", "mg4-eh32-001")!!
        set(value) { prefs.edit().putString("vehicle-id", value).apply() }

    var headUnitMake: String
        get() = prefs.getString("head-unit-make", "SAIC")!!
        set(value) { prefs.edit().putString("head-unit-make", value).apply() }

    /** Announce MG4 SoC via Android Auto VehicleEnergyModel for Google Maps. */
    var batteryForGoogleMaps: Boolean
        get() = prefs.getBoolean("battery-for-google-maps", true)
        set(value) { prefs.edit().putBoolean("battery-for-google-maps", value).apply() }

    /** MG4 version for the Maps energy model: "auto" (from the car's pack) or a [com.andrerinas.openheadunit.vehicle.Mg4Variant] key. */
    var mg4Variant: String
        get() = prefs.getString("mg4-variant", com.andrerinas.openheadunit.vehicle.Mg4Variant.AUTO)!!
        set(value) { prefs.edit().putString("mg4-variant", value).apply() }

    /** Switch battery heating on before a charging stop on the route (off by default). */
    var batteryPreheatBeforeCharger: Boolean
        get() = prefs.getBoolean("battery-preheat-before-charger", false)
        set(value) { prefs.edit().putBoolean("battery-preheat-before-charger", value).apply() }

    /** How long before the charging stop, in minutes (5 to 60, in steps of 5). */
    var batteryPreheatMinutes: Int
        get() = prefs.getInt("battery-preheat-minutes", 30).coerceIn(5, 60)
        set(value) { prefs.edit().putInt("battery-preheat-minutes", value.coerceIn(5, 60)).apply() }

    /**
     * When true, [com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider] uses the demo
     * SoC/range/capacity fields below instead of EVHardware (for desk / non-MG4 testing).
     */
    var batteryDemoMode: Boolean
        get() = prefs.getBoolean("battery-demo-mode", false)
        set(value) { prefs.edit().putBoolean("battery-demo-mode", value).apply() }

    /** Demo battery state of charge, 1–100. */
    var batteryDemoPercent: Int
        get() = prefs.getInt("battery-demo-percent", 72).coerceIn(1, 100)
        set(value) { prefs.edit().putInt("battery-demo-percent", value.coerceIn(1, 100)).apply() }

    /** Demo remaining range in kilometres. */
    var batteryDemoRangeKm: Int
        get() = prefs.getInt("battery-demo-range-km", 280).coerceAtLeast(1)
        set(value) { prefs.edit().putInt("battery-demo-range-km", value.coerceAtLeast(1)).apply() }

    /**
     * User-declared net (usable) pack capacity when new, in kWh.
     * Placeholder default 61 is only a MG4 Long Range suggestion — not measured on the car.
     * Effective energy for Maps = [batteryNetCapacityKwh] × [batteryStateOfHealthPercent] / 100.
     */
    var batteryNetCapacityKwh: Float
        get() {
            if (prefs.contains("battery-net-capacity-v2-kwh")) {
                return prefs.getFloat("battery-net-capacity-v2-kwh", 61f).coerceIn(1f, 200f)
            }
            if (prefs.contains("battery-net-capacity-kwh")) {
                return currentPackFigure(prefs.getFloat("battery-net-capacity-kwh", 61f)).coerceIn(1f, 200f)
            }
            if (prefs.contains("battery-demo-capacity-kwh-f")) {
                return currentPackFigure(prefs.getFloat("battery-demo-capacity-kwh-f", 61f)).coerceIn(1f, 200f)
            }
            if (prefs.contains("battery-demo-capacity-kwh")) {
                return prefs.getInt("battery-demo-capacity-kwh", 64).toFloat().coerceIn(1f, 200f)
            }
            return 61f
        }
        set(value) {
            prefs.edit()
                .putFloat("battery-net-capacity-v2-kwh", value.coerceIn(1f, 200f))
                .remove("battery-net-capacity-kwh")
                .remove("battery-demo-capacity-kwh-f")
                .remove("battery-demo-capacity-kwh")
                .apply()
        }

    /** A battery version saved with its former figure (before 2.2.2) moves to the current one. */
    private fun currentPackFigure(kwh: Float): Float = when {
        kotlin.math.abs(kwh - 50.8f) < 0.05f -> 49f
        kotlin.math.abs(kwh - 61.7f) < 0.05f -> 61f
        kotlin.math.abs(kwh - 74.4f) < 0.05f -> 72.5f
        else -> kwh
    }

    /** Pack state of health 1–100%, including decimal values such as 98.75. */
    var batteryStateOfHealthPercent: Float
        get() = try {
            prefs.getFloat("battery-state-of-health-percent", 100f).coerceIn(1f, 100f)
        } catch (_: ClassCastException) {
            // Migrate values written by versions where SOH was an integer slider.
            prefs.getInt("battery-state-of-health-percent", 100).toFloat().also {
                prefs.edit().putFloat("battery-state-of-health-percent", it).apply()
            }.coerceIn(1f, 100f)
        }
        set(value) {
            prefs.edit().putFloat("battery-state-of-health-percent", value.coerceIn(1f, 100f)).apply()
        }

    /**
     * [batteryNetCapacityKwh] was set by hand. Otherwise BatteryCapacityResolver finds the
     * capacity. Values saved before this option are kept when they differ from the old default.
     */
    var batteryCapacityManual: Boolean
        get() = prefs.getBoolean(
            "battery-capacity-manual",
            listOf("battery-net-capacity-v2-kwh", "battery-net-capacity-kwh", "battery-demo-capacity-kwh-f", "battery-demo-capacity-kwh")
                .any(prefs::contains) && kotlin.math.abs(batteryNetCapacityKwh - 61f) > 0.05f,
        )
        set(value) { prefs.edit().putBoolean("battery-capacity-manual", value).apply() }

    /** [batteryStateOfHealthPercent] was set by hand. Otherwise MG4 Dash's estimate, or 100 %. */
    var batterySohManual: Boolean
        get() = prefs.getBoolean(
            "battery-soh-manual",
            prefs.contains("battery-state-of-health-percent") && batteryStateOfHealthPercent < 99.95f,
        )
        set(value) { prefs.edit().putBoolean("battery-soh-manual", value).apply() }

    /** Net × SOH — capacity Wh sent to VehicleEnergyModel. */
    val batteryEffectiveNetCapacityKwh: Float
        get() = (batteryNetCapacityKwh * batteryStateOfHealthPercent / 100f).coerceIn(1f, 200f)

    @Deprecated("Use batteryNetCapacityKwh", ReplaceWith("batteryNetCapacityKwh"))
    var batteryDemoCapacityKwh: Float
        get() = batteryNetCapacityKwh
        set(value) { batteryNetCapacityKwh = value }

    var headUnitModel: String
        get() = prefs.getString("head-unit-model", "SWI69")!!
        set(value) { prefs.edit().putString("head-unit-model", value).apply() }

    var videoCodec: String
        get() = prefs.getString("video-codec", "Auto")!!
        set(value) { prefs.edit().putString("video-codec", value).apply() }

    /**
     * 30 frames per second for everyone (no choice since 2.2.8): half the frames for the phone to
     * encode and send over Wi-Fi, smooth enough in a car. The former choice of 60 is ignored.
     */
    val fpsLimit: Int get() = 30

    var hasAcceptedDisclaimer: Boolean
        get() = prefs.getBoolean("has-accepted-disclaimer", false)
        set(value) { prefs.edit().putBoolean("has-accepted-disclaimer", value).apply() }

    var hasCompletedSetupWizard: Boolean
        get() = prefs.getBoolean("has-completed-setup-wizard", false)
        set(value) { prefs.edit().putBoolean("has-completed-setup-wizard", value).apply() }

    // Version of the onboarding flow the user has already seen. When this is lower than
    // CURRENT_ONBOARDING_VERSION the wizard is shown again (so upgraders see new steps once).
    // Migration: users who finished the old dialog wizard are treated as having seen version 1.
    var onboardingVersion: Int
        get() {
            if (!prefs.contains("onboarding-version") &&
                prefs.getBoolean("has-completed-setup-wizard", false)) {
                return 1
            }
            return prefs.getInt("onboarding-version", 0)
        }
        set(value) { prefs.edit().putInt("onboarding-version", value).apply() }

    // One-shot: the wizard changed the rendering backend, so on the next projection we ask the user
    // to confirm the picture is visible (a wrong renderer can leave a black screen while audio still
    // works, and a broken SurfaceView cannot be detected automatically). See issue #767.
    var pendingRendererConfirm: Boolean
        get() = prefs.getBoolean("pending-renderer-confirm", false)
        set(value) { prefs.edit().putBoolean("pending-renderer-confirm", value).apply() }

    // How the user primarily connects. Drives which options are surfaced in the Basic tab
    // (e.g. cable users do not see the Wireless Connection group there). UNSET shows everything.
    var primaryConnection: ConnectionKind
        get() = ConnectionKind.fromInt(prefs.getInt("primary-connection", ConnectionKind.ALL.value))
        set(value) { prefs.edit().putInt("primary-connection", value.value).apply() }

    /**
     * The connection types the user actually uses (multi-select). Drives which settings are shown.
     * Empty = nothing chosen yet, so everything is shown. Migrated once from the legacy
     * single-choice [primaryConnection].
     *
     * v2 defaults to USB+WiFi (was WiFi-only via the old NATIVE_AA silent default).
     */
    var connectionModes: Set<ConnectionMode>
        get() {
            prefs.getStringSet(KEY_CONNECTION_MODES, null)?.let { stored ->
                return stored.mapNotNull { ConnectionMode.fromKey(it) }.toSet()
            }
            val legacy = prefs.getStringSet("connection-modes", null)
                ?.mapNotNull { ConnectionMode.fromKey(it) }
                ?.toSet()
            // Old auto-default was WiFi-only (NATIVE_AA migrate); expand that to USB+WiFi.
            // Keep Self / other multi-select choices the user actually made.
            val result = when {
                legacy == null -> setOf(ConnectionMode.USB, ConnectionMode.WIFI)
                legacy == setOf(ConnectionMode.WIFI) || legacy == setOf(ConnectionMode.USB) ->
                    setOf(ConnectionMode.USB, ConnectionMode.WIFI)
                else -> legacy
            }
            connectionModes = result
            return result
        }
        set(value) {
            prefs.edit().putStringSet(KEY_CONNECTION_MODES, value.map { it.key }.toSet()).apply()
        }

    private fun migrateLegacyConnectionModes(): Set<ConnectionMode> = when (primaryConnection) {
        ConnectionKind.USB_CABLE, ConnectionKind.USB_WIRELESS_ADAPTER -> setOf(ConnectionMode.USB)
        ConnectionKind.WIFI -> setOf(ConnectionMode.WIFI)
        // Former silent default; DiAuto-MG4 ships USB+WiFi in Advanced → Connection mode.
        ConnectionKind.NATIVE_AA -> setOf(ConnectionMode.USB, ConnectionMode.WIFI)
        ConnectionKind.SELF_MODE -> setOf(ConnectionMode.SELF)
        ConnectionKind.ALL -> setOf(ConnectionMode.USB, ConnectionMode.WIFI)
        ConnectionKind.UNSET -> emptySet()
    }

    /** Whether USB-related settings should be shown (empty selection shows everything). */
    fun showsUsb(): Boolean = connectionModes.isEmpty() || ConnectionMode.USB in connectionModes
    /** Whether WiFi/wireless settings should be shown (empty selection shows everything). */
    fun showsWifi(): Boolean = connectionModes.isEmpty() || ConnectionMode.WIFI in connectionModes
    /** The external-GPS choice only applies when a phone is connected; false only for Self-only. */
    fun showsExternalGps(): Boolean = showsUsb() || showsWifi()

    var autoConnectLastSession: Boolean
        get() = prefs.getBoolean("auto-connect-last-session", true)
        set(value) { prefs.edit().putBoolean("auto-connect-last-session", value).apply() }

    var autoConnectSingleUsbDevice: Boolean
        get() = prefs.getBoolean("auto-connect-single-usb", false)
        set(value) { prefs.edit().putBoolean("auto-connect-single-usb", value).apply() }

    var lastConnectionType: String
        get() = prefs.getString("last-connection-type", "")!!
        set(value) { prefs.edit().putString("last-connection-type", value).apply() }

    var lastConnectionIp: String
        get() = prefs.getString("last-connection-ip", "")!!
        set(value) { prefs.edit().putString("last-connection-ip", value).apply() }

    var lastConnectionUsbDevice: String
        get() = prefs.getString("last-connection-usb-device", "")!!
        set(value) { prefs.edit().putString("last-connection-usb-device", value).apply() }

    fun saveLastConnection(type: String, ip: String = "", usbDevice: String = "") {
        lastConnectionType = type
        lastConnectionIp = ip
        lastConnectionUsbDevice = usbDevice
    }

    fun clearLastConnection() {
        lastConnectionType = ""
        lastConnectionIp = ""
        lastConnectionUsbDevice = ""
    }

    var enableAudioSink: Boolean
        get() = prefs.getBoolean("enable-audio-sink", true)
        set(value) { prefs.edit().putBoolean("enable-audio-sink", value).apply() }

    /**
     * Hybrid: AA video over Wi‑Fi, music on car Bluetooth/A2DP (MEDIA sink omitted — Wi‑Fi
     * media PCM stutters on MG4). Default OFF since v5: music goes over Android Auto like the stock app.
     */
    var musicViaBluetooth: Boolean
        get() = prefs.getBoolean(KEY_MUSIC_VIA_BLUETOOTH, false)
        set(value) { prefs.edit().putBoolean(KEY_MUSIC_VIA_BLUETOOTH, value).apply() }

    /**
     * When hybrid ([musicViaBluetooth]) is on and AA connects, ask SAIC media to select
     * Bluetooth Music (`requestBtAudioFocus` then `play`) — same as the home music card.
     * Default off; test toggle for MG4 / SAIC.
     */
    var forceBtMusicOnConnect: Boolean
        get() = prefs.getBoolean(KEY_FORCE_BT_MUSIC_ON_CONNECT, false)
        set(value) { prefs.edit().putBoolean(KEY_FORCE_BT_MUSIC_ON_CONNECT, value).apply() }

    fun effectivePlaybackFocusMode(context: Context): PlaybackFocusPolicy.Mode =
        if (musicViaBluetooth) PlaybackFocusPolicy.Mode.NEVER else playbackFocusMode

    @Suppress("DEPRECATION")
    val displayRefreshRate: Float
        get() = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.refreshRate


    // Whether AA playback takes system audio focus, so another local player (typically the car
    // radio) pauses while it runs. AUTO skips it when a Bluetooth media link is up, because the
    // A2DP sink answers our focus grab by pausing the phone that is feeding us. See
    // PlaybackFocusPolicy for the whole story; ALWAYS and NEVER are the manual overrides.
    var playbackFocusMode: PlaybackFocusPolicy.Mode
        get() = PlaybackFocusPolicy.Mode.fromInt(
            prefs.getInt("playback-focus-mode", PlaybackFocusPolicy.Mode.AUTO.value)
        )
        set(value) { prefs.edit().putInt("playback-focus-mode", value.value).apply() }

    // Whether the physical media buttons reach Android Auto, or are left to the Bluetooth side that
    // may already act on the same press — two consumers of one button skip two tracks. See
    // MediaKeyRoutingPolicy. ALWAYS is the stored zero value so an unset preference keeps the
    // behaviour every existing install has.
    var mediaKeyRouting: MediaKeyRoutingPolicy.Mode
        get() = MediaKeyRoutingPolicy.Mode.fromInt(
            prefs.getInt("media-key-routing", MediaKeyRoutingPolicy.Mode.ALWAYS.value)
        )
        set(value) { prefs.edit().putInt("media-key-routing", value.value).apply() }

    /** Voice / nav / media on separate Android streams — helps calls not share MUSIC with radio. */
    var separateAudioStreams: Boolean
        get() = prefs.getBoolean("separate-audio-streams-v3", true)
        set(value) { prefs.edit().putBoolean("separate-audio-streams-v3", value).apply() }

    var micInputSource: Int
        get() = prefs.getInt("mic-input-source", 0) // Default: DEFAULT
        set(value) { prefs.edit().putInt("mic-input-source", value).apply() }

    var audioLatencyMultiplier: Int
        get() = prefs.getInt("audio-latency-multiplier", 8)
        set(value) { prefs.edit().putInt("audio-latency-multiplier", value).apply() }

    /**
     * Wi‑Fi MEDIA channel jitter before play() (ms). Used when music is not via car Bluetooth.
     * Presets match DiPlay: 500 / 750 / 1000. Nav and speech stay low-latency.
     */
    var mediaAudioBufferMillis: Int
        get() = com.andrerinas.openheadunit.decoder.MediaAudioBuffer.sanitize(
            prefs.getInt(KEY_MEDIA_AUDIO_BUFFER_MS, com.andrerinas.openheadunit.decoder.MediaAudioBuffer.DEFAULT_MILLIS),
        )
        set(value) {
            prefs.edit().putInt(
                KEY_MEDIA_AUDIO_BUFFER_MS,
                com.andrerinas.openheadunit.decoder.MediaAudioBuffer.sanitize(value),
            ).apply()
        }

    // Chunks the audio thread may hold before it starts dropping, or 0 for no limit. Bounded by
    // default: with no limit a link that stalls for a few hundred milliseconds hands over the
    // backlog in one burst and every chunk of it is played, so audio ends up running that far
    // behind the picture and never catches up. Dropping instead costs a moment of sound and keeps
    // the two together. 0 remains selectable for anyone who prefers the gap-free audio.
    //
    // The bound has to clear the window we hand the phone, or we drop sound the protocol told it
    // to send: AapControl advertises max_unacked 30 for wireless audio, so a burst that size is
    // legal and must fit. A chunk is one AAP message and its duration follows the channel's
    // config: around 20ms on 48kHz stereo media, several times that on the 16kHz mono guidance
    // channel, so this cannot be stated in milliseconds from here.
    var audioQueueCapacity: Int
        get() = prefs.getInt("audio-queue-capacity", 50)
        set(value) { prefs.edit().putInt("audio-queue-capacity", value).apply() }

    /**
     * AAC-LC for AA audio sinks. Less Wi‑Fi bandwidth than PCM — preferred when trying music
     * over Wi‑Fi (hybrid off). Phone must accept the codec; turn off if audio fails to start.
     */
    var useAacAudio: Boolean
        get() = useAacAudioChoice ?: false
        set(value) { prefs.edit().putBoolean(KEY_USE_AAC_AUDIO, value).apply() }

    /**
     * The driver's own choice, or null when the option was never set: then uncompressed music by
     * default, except on a 2.4 GHz hotspot (aap/MusicCodecPolicy).
     */
    val useAacAudioChoice: Boolean?
        get() = if (prefs.contains(KEY_USE_AAC_AUDIO)) prefs.getBoolean(KEY_USE_AAC_AUDIO, true) else null

    var micEchoCanceler: Boolean
        get() = prefs.getBoolean("mic-echo-canceler", false)
        set(value) { prefs.edit().putBoolean("mic-echo-canceler", value).apply() }

    // Attach dummy Equalizer effect to the AudioTrack session to force HW DSP hardware routing
    var attachHwDspEqualizer: Boolean
        get() = prefs.getBoolean("attach_hw_dsp_equalizer", false)
        set(value) { prefs.edit().putBoolean("attach_hw_dsp_equalizer", value).apply() }

    var micNoiseSuppressor: Boolean
        get() = prefs.getBoolean("mic-noise-suppressor", false)
        set(value) { prefs.edit().putBoolean("mic-noise-suppressor", value).apply() }

    var micAutoGainControl: Boolean
        get() = prefs.getBoolean("mic-auto-gain-control", false)
        set(value) { prefs.edit().putBoolean("mic-auto-gain-control", value).apply() }

    var useNativeSsl: Boolean
        get() = prefs.getBoolean("use-native-ssl", false)
        set(value) { prefs.edit().putBoolean("use-native-ssl", value).apply() }

    var autoStartOnUsb: Boolean
        get() = prefs.getBoolean("auto-start-on-usb", false)
        set(value) { prefs.edit().putBoolean("auto-start-on-usb", value).apply() }

    /**
     * Android Auto takes the screen when the phone connects; otherwise it stays in the background,
     * offered to the launchers as the Android Auto source, until the car's Android Auto button opens it.
     */
    /**
     * The car's quick settings pull-down over Android Auto (#21): the screen then opens under its own name, so
     * the car allows the pull-down, but the SWI68 incoming call banner shows over it again (#4). Off by default:
     * MG4 Dash's shortcuts menu gives the climate over Android Auto instead.
     */
    var carPullDownOverAndroidAuto: Boolean
        get() = prefs.getBoolean("car-pulldown-over-aa", false)
        set(value) {
            prefs.edit().putBoolean("car-pulldown-over-aa", value).apply()
            // MG4 Dash makes its top strip transparent to touches while the car keeps the top (2026-11-17).
            // A screen already open keeps the name it opened under: it tells MG4 Dash itself when it opens.
            // Not for another phone's own settings (#90): they change nothing on the screen now.
            if (store == null) com.andrerinas.openheadunit.aap.Mg4DashContract.publishCarPullDownOnChange(
                context, value, com.andrerinas.openheadunit.aap.AapProjectionActivity.openScreens)
        }

    var openProjectionOnConnect: Boolean
        get() = prefs.getBoolean("open-projection-on-connect", true)
        set(value) { prefs.edit().putBoolean("open-projection-on-connect", value).apply() }

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto-start-on-boot", true)
        set(value) {
            prefs.edit().putBoolean("auto-start-on-boot", value).apply()
            // The Bluetooth and boot receivers read the device-protected copy: keep it in step,
            // or "No" only took effect at the next app start (#27). A phone's own value counts too (#90).
            syncAutoStartOnBootToDeviceStorage(context, startsWithCar(context))
        }

    /** Native AA RFCOMM servers in a row that died without accepting a connection. */
    var nativeAaServerFailures: Int
        get() = prefs.getInt("native-aa-server-failures", 0)
        set(value) { prefs.edit().putInt("native-aa-server-failures", value).apply() }

    /** Open the app's own screen at car start (off: connect in the background, show the projection once connected). */
    var showAppOnCarStart: Boolean
        get() = prefs.getBoolean("show-app-on-car-start", false)
        set(value) { prefs.edit().putBoolean("show-app-on-car-start", value).apply() }

    var autoStartOnScreenOn: Boolean
        get() = prefs.getBoolean("auto-start-on-screen-on", false)
        set(value) { prefs.edit().putBoolean("auto-start-on-screen-on", value).apply() }

    var listenForUsbDevices: Boolean
        get() = prefs.getBoolean("listen-for-usb-devices", true)
        set(value) { prefs.edit().putBoolean("listen-for-usb-devices", value).apply() }

    /**
     * When true, force-stop the OEM AllGo / SAIC Android Auto packages while DiAuto is running so
     * wired USB goes to DiAuto first. Runtime only — never disables those packages permanently.
     */
    var blockOemAndroidAutoWhileRunning: Boolean
        get() = prefs.getBoolean("block-oem-android-auto-while-running", false)
        set(value) { prefs.edit().putBoolean("block-oem-android-auto-while-running", value).apply() }

    var showToastMessages: Boolean
        get() = prefs.getBoolean("show-toast-messages", true)
        set(value) { prefs.edit().putBoolean("show-toast-messages", value).apply() }

    var reopenOnReconnection: Boolean
        get() = prefs.getBoolean("reopen-on-reconnection", true)
        set(value) { prefs.edit().putBoolean("reopen-on-reconnection", value).apply() }

    /** When true, inactive OEM launcher Android Auto tile tap opens DiAuto. */
    var openOnLauncherAndroidAutoClick: Boolean
        get() = prefs.getBoolean("open-on-launcher-aa-click", true)
        set(value) { prefs.edit().putBoolean("open-on-launcher-aa-click", value).apply() }

    var autoConnectPriorityOrder: List<String>
        get() {
            val stored = prefs.getString("auto-connect-priority-order", null)
            val order = if (stored.isNullOrEmpty()) {
                DEFAULT_AUTO_CONNECT_ORDER.toMutableList()
            } else {
                stored.split(",").toMutableList()
            }
            // Migration safety: append any missing methods at end
            for (method in DEFAULT_AUTO_CONNECT_ORDER) {
                if (method !in order) {
                    order.add(method)
                }
            }
            // Remove unknown methods
            order.retainAll(DEFAULT_AUTO_CONNECT_ORDER)
            return order
        }
        set(value) {
            prefs.edit().putString("auto-connect-priority-order", value.joinToString(",")).apply()
        }

    /** The phones DiAuto connects, in the driver's order of priority (first = preferred). */
    var autoStartBluetoothDeviceMacs: Set<String>
        get() {
            var macs = prefs.getStringSet("auto-start-bt-macs", null)
            if (macs == null) {
                val legacyMac = prefs.getString("auto-start-bt-mac", "") ?: ""
                macs = if (legacyMac.isNotEmpty()) setOf(legacyMac) else emptySet()
                prefs.edit().putStringSet("auto-start-bt-macs", macs).apply()
            }
            val order = prefs.getString("auto-start-bt-order", "").orEmpty().split(',').filter { it in macs }
            return LinkedHashSet(order + macs.sorted())
        }
        set(value) {
            prefs.edit()
                .putStringSet("auto-start-bt-macs", value)
                .putString("auto-start-bt-order", value.joinToString(","))
                .apply()
        }

    var autoStartBluetoothDeviceName: String
        get() = prefs.getString("auto-start-bt-name", "")!!
        set(value) { prefs.edit().putString("auto-start-bt-name", value).apply() }

    var autoStartBluetoothDeviceMac: String
        get() = autoStartBluetoothDeviceMacs.firstOrNull() ?: ""
        set(value) {
            val current = autoStartBluetoothDeviceMacs.toMutableSet()
            if (value.isNotEmpty()) {
                current.add(value)
            } else {
                current.clear()
            }
            autoStartBluetoothDeviceMacs = current
        }

    var appLanguage: String
        get() = LocaleHelper.preference(context)
        set(value) { LocaleHelper.save(context, value) }

    var mediaVolumeOffset: Int
        get() = prefs.getInt("media-volume-offset", 0)
        set(value) { prefs.edit().putInt("media-volume-offset", value).apply() }

    var assistantVolumeOffset: Int
        // v3: back to no boost by default. Prompts arrive near full scale, so any boost goes
        // through the limiter and degrades the voice; the car's volume makes it louder cleanly.
        get() = prefs.getInt("assistant-volume-offset-v3", DEFAULT_VOICE_VOLUME_OFFSET)
        set(value) { prefs.edit().putInt("assistant-volume-offset-v3", value).apply() }

    var navigationVolumeOffset: Int
        get() = prefs.getInt("navigation-volume-offset-v3", DEFAULT_VOICE_VOLUME_OFFSET)
        set(value) { prefs.edit().putInt("navigation-volume-offset-v3", value).apply() }

    // Custom loading screen
    var loadingScreenMediaPath: String
        get() = prefs.getString("loading-screen-media-path", "")!!
        set(value) { prefs.edit().putString("loading-screen-media-path", value).apply() }

    var loadingScreenMediaType: String
        get() = prefs.getString("loading-screen-media-type", "")!!
        set(value) { prefs.edit().putString("loading-screen-media-type", value).apply() }

    var loadingScreenShowText: Boolean
        get() = prefs.getBoolean("loading-screen-show-text", false)
        set(value) { prefs.edit().putBoolean("loading-screen-show-text", value).apply() }

    var loadingScreenKeepAspectRatio: Boolean
        get() = prefs.getBoolean("loading-screen-keep-aspect-ratio", true)
        set(value) { prefs.edit().putBoolean("loading-screen-keep-aspect-ratio", value).apply() }

    var loadingScreenLoopVideo: Boolean
        get() = prefs.getBoolean("loading-screen-loop-video", true)
        set(value) { prefs.edit().putBoolean("loading-screen-loop-video", value).apply() }

    var loadingScreenScalePercent: Int
        get() = prefs.getInt("loading-screen-scale-percent", 100)
        set(value) { prefs.edit().putInt("loading-screen-scale-percent", value).apply() }

    @SuppressLint("ApplySharedPref")
    fun commit() {
        prefs.edit().commit()
    }

    @SuppressLint("ApplySharedPref")
    fun reset() {
        prefs.edit().clear().commit()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            syncAutoStartOnBootToDeviceStorage(context, false)
            syncAutoStartOnScreenOnToDeviceStorage(context, false)
            syncAutoStartOnUsbToDeviceStorage(context, false)
            syncListenForUsbDevicesToDeviceStorage(context, true)
            syncAutoStartBtMacToDeviceStorage(context, "")
        }
    }

    enum class Resolution(val id: Int, val resName: String, val width: Int, val height: Int, val codec: Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType?) {
        AUTO(0, "Auto",0, 0, null),
        _800x480(1, "480p", 800, 480, Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480),
        _1280x720(2, "720p", 1280, 720, Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720),
        _1920x1080(3, "1080p", 1920, 1080, Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1920x1080),
        _2560x1440(4, "1440p (2K)", 2560, 1440, Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._2560x1440),
        _3840x2160(5, "2160p (4K)", 3840, 2160, Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._3840x2160);

        companion object {
            private val map = values().associateBy(Resolution::id)
            fun fromId(id: Int) = map[id]
            val allRes: Array<String>
                get() = values().map { it.resName }.toTypedArray()
            val allResolutions: Array<Resolution>
                get() = values()
        }
    }

    enum class ConnectionKind(val value: Int) {
        UNSET(-1),
        USB_CABLE(0),
        USB_WIRELESS_ADAPTER(1),
        WIFI(2),
        NATIVE_AA(3),
        SELF_MODE(4),
        ALL(5);

        val isWireless: Boolean
            get() = this == USB_WIRELESS_ADAPTER || this == WIFI || this == NATIVE_AA

        /** Whether USB-only settings should be hidden for this connection choice. */
        fun hidesUsb(): Boolean = this == WIFI || this == NATIVE_AA || this == SELF_MODE

        /** Whether WiFi/Bluetooth settings should be hidden for this connection choice.
         * (Bluetooth is used to bridge WiFi, so it counts as WiFi scope.) */
        fun hidesWifi(): Boolean = this == USB_CABLE || this == USB_WIRELESS_ADAPTER || this == SELF_MODE

        companion object {
            private val map = values().associateBy(ConnectionKind::value)
            fun fromInt(value: Int) = map[value] ?: UNSET
        }
    }

    /** A connection type the user can pick in the multi-select (USB, WiFi or Self Mode). */
    enum class ConnectionMode(val key: String) {
        USB("usb"), WIFI("wifi"), SELF("self");

        companion object {
            fun fromKey(k: String) = values().firstOrNull { it.key == k }
        }
    }

    enum class NightMode(val value: Int) {
        AUTO(0),
        DAY(1),
        NIGHT(2),
        MANUAL_TIME(3),
        LIGHT_SENSOR(4),
        SCREEN_BRIGHTNESS(5),
        CAR_SIGNAL(6),
        LOCATION(7),
        /** Sunset to sunrise at the car's position (what AUTO did before it followed the car). */
        SUN(8);

        companion object {
            private val map = NightMode.values().associateBy(NightMode::value)
            fun fromInt(value: Int) = map[value]
        }
    }

    var nightModeManualStart: Int
        get() = prefs.getInt("night-mode-manual-start", 1140) // Default 19:00 (19 * 60)
        set(value) {
            prefs.edit().putInt("night-mode-manual-start", value).apply()
        }

    var nightModeManualEnd: Int
        get() = prefs.getInt("night-mode-manual-end", 420) // Default 07:00 (7 * 60)
        set(value) {
            prefs.edit().putInt("night-mode-manual-end", value).apply()
        }

    // Shared fixed point used as the sunrise/sunset reference when [useFixedSunriseLocation]
    // is on. Used by BOTH the app theme (AppTheme.AUTO_SUNRISE) and the Android Auto night
    // mode (NightMode.AUTO) so head units without GPS still compute correct day/night.
    // Defaults mirror lastKnownLocation.
    var useFixedSunriseLocation: Boolean
        get() = prefs.getBoolean("use-fixed-sun-location", false)
        set(value) { prefs.edit().putBoolean("use-fixed-sun-location", value).apply() }

    var fixedSunriseLatitude: Double
        get() = java.lang.Double.longBitsToDouble(
            prefs.getLong("fixed-sun-latitude", (32.0864169).toRawBits())
        )
        set(value) {
            prefs.edit().putLong("fixed-sun-latitude", value.toRawBits()).apply()
        }

    var fixedSunriseLongitude: Double
        get() = java.lang.Double.longBitsToDouble(
            prefs.getLong("fixed-sun-longitude", (34.7557871).toRawBits())
        )
        set(value) {
            prefs.edit().putLong("fixed-sun-longitude", value.toRawBits()).apply()
        }


    // Suppresses the "internet required" notice before opening the map picker once the
    // user has chosen "don't show again".
    var hideMapInternetNotice: Boolean
        get() = prefs.getBoolean("hide-map-internet-notice", false)
        set(value) { prefs.edit().putBoolean("hide-map-internet-notice", value).apply() }

    // User-defined places (Home, Garage, ...) for the "Location (by area)" theme mode.
    var geofenceLocations: List<com.andrerinas.openheadunit.location.GeofenceLocation>
        get() = com.andrerinas.openheadunit.location.GeofenceLocation.listFromJson(
            prefs.getString("geofence-locations", "[]")
        )
        set(value) {
            val json = com.andrerinas.openheadunit.location.GeofenceLocation.listToJson(value)
            prefs.edit().putString("geofence-locations", json).apply()
        }

    // Appearance to use in "Location (by area)" mode when outside every saved place.
    var locationOutsideNight: Boolean
        get() = prefs.getBoolean("location-outside-night", false)
        set(value) { prefs.edit().putBoolean("location-outside-night", value).apply() }

    // App Theme independent threshold/time settings (separate from Night Mode)
    var appThemeThresholdLux: Int
        get() = prefs.getInt("app-theme-threshold-lux", 100)
        set(value) { prefs.edit().putInt("app-theme-threshold-lux", value).apply() }

    var appThemeThresholdBrightness: Int
        get() = prefs.getInt("app-theme-threshold-brightness", 100)
        set(value) { prefs.edit().putInt("app-theme-threshold-brightness", value).apply() }

    var appThemeManualStart: Int
        get() = prefs.getInt("app-theme-manual-start", 1140)
        set(value) { prefs.edit().putInt("app-theme-manual-start", value).apply() }

    var appThemeManualEnd: Int
        get() = prefs.getInt("app-theme-manual-end", 420)
        set(value) { prefs.edit().putInt("app-theme-manual-end", value).apply() }
    var showFpsCounter: Boolean
        get() = prefs.getBoolean("show-fps-counter", false)
        set(value) {
            prefs.edit().putBoolean("show-fps-counter", value).apply()
        }

    companion object {
        const val MAP_TARGET_CLUSTER = 0
        const val MAP_TARGET_DASH = 1
        const val MAP_THEME_AUTO = 0
        const val MAP_THEME_LIGHT = 1
        const val MAP_THEME_DARK = 2
        /**
         * DiAuto's own ABRP "Telemetry-Only" API key (free, from abetterrouteplanner.com/resources/api).
         * Not a secret: it names the app sending, the user's token names the car.
         */
        const val ABRP_DEFAULT_API_KEY = "7278aff7-d840-4a1e-a2c8-86676efd5e77"

        /** Voice (assistant + navigation) level above the music, in %; the slider runs -50 … +200. */
        const val DEFAULT_VOICE_VOLUME_OFFSET = 0
        const val MAX_VOICE_VOLUME_OFFSET = 200
        const val PREFS_NAME = "settings"

        const val CONNECTION_TYPE_WIFI = "wifi"
        const val CONNECTION_TYPE_USB = "usb"
        const val CONNECTION_TYPE_NEARBY = "nearby"

        /** SharedPreferences key; also used by [AapService] for change listener.
         *  Was sync-media-session-aa-metadata (default OFF). v2 defaults ON for Allgo-like publish. */
        const val KEY_SYNC_MEDIA_SESSION_AA_METADATA = "sync-media-session-aa-metadata-v2"

        /** SharedPreferences key; also used by [AapService] for change listener. */
        // Was "log-level" (default Info). Renamed so upgrades reset to Silent.
        const val KEY_LOG_LEVEL = "log-level-v3"
        const val KEY_LOG_SOURCE = "log-source-v2"
        const val KEY_LOG_LOCATION = "log-location-v2"
        // Was music-via-bluetooth / v2 (ON) / v3 (OFF) / v4 (ON). v5 resets upgrades to OFF: music over Android Auto.
        const val KEY_MUSIC_VIA_BLUETOOTH = "music-via-bluetooth-v5"
        // Was connection-modes (WiFi-only via NATIVE_AA default). v2 defaults to USB+WiFi.
        const val KEY_CONNECTION_MODES = "connection-modes-v2"
        // Was stretch_to_fill (default ON). v2 resets upgrades to OFF.
        const val KEY_STRETCH_TO_FILL = "stretch-to-fill-v2"
        // Was auto-enable-hotspot (default OFF). v2 resets upgrades to ON.
        const val KEY_AUTO_ENABLE_HOTSPOT = "auto-enable-hotspot-v2"
        const val KEY_FORCE_BT_MUSIC_ON_CONNECT = "force-bt-music-on-connect"
        const val KEY_MEDIA_AUDIO_BUFFER_MS = "media-audio-buffer-ms"
        /** Bumped key so upgrades pick AAC default on for Wi‑Fi audio trials. */
        const val KEY_USE_AAC_AUDIO = "use-aac-audio-v2"
        // Was view-mode / dpi-pixel-density / fps-limit. Renamed so upgrades pick AllGo MG4 defaults
        // (SurfaceView, Auto DPI→227@1080p, 30 fps) instead of keeping TextureView/60 fps.
        const val KEY_VIEW_MODE = "view-mode-allgo"
        const val KEY_DPI_PIXEL_DENSITY = "dpi-pixel-density-allgo"
        /** Display settings kept for each phone (#90), see PhoneProfiles. */
        const val KEY_PHONE_PROFILES = "phone-profiles"

        /** Persist whether log capture should be active across restarts. */
        const val KEY_LOG_CAPTURE_ENABLED = "log-capture-enabled-v2"
        /** Logs off by default from 2.2.1-beta25 on (the earlier key defaulted to on). */
        const val KEY_LOG_CAPTURE_ENABLED_V2 = "log-capture-enabled-v4"

        const val KEY_MEDIA_VOLUME_OFFSET = "media-volume-offset"
        const val KEY_ASSISTANT_VOLUME_OFFSET = "assistant-volume-offset"
        const val KEY_NAVIGATION_VOLUME_OFFSET = "navigation-volume-offset"

        const val AUTO_CONNECT_LAST_SESSION = "last-session"
        const val AUTO_CONNECT_SELF_MODE = "self-mode"
        const val AUTO_CONNECT_SINGLE_USB = "single-usb"

        val DEFAULT_AUTO_CONNECT_ORDER = listOf(
            AUTO_CONNECT_LAST_SESSION,
            AUTO_CONNECT_SELF_MODE,
            AUTO_CONNECT_SINGLE_USB
        )

        private const val DEVICE_PREFS_NAME = "settings_device_protected"
        private const val KEY_AUTO_START_ON_BOOT = "auto-start-on-boot"

        /**
         * Reads auto-start-on-boot from device-protected storage (API 24+),
         * falling back to regular prefs on older devices.
         * Safe to call during locked boot when credential storage is unavailable.
         */
        fun isAutoStartOnBootEnabled(context: Context): Boolean {
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
            return prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false)
        }

        /**
         * Whether MG4Link starts with the car: the car's own Start with the car, or, with settings
         * for each phone (#90), a phone of its own that connects wirelessly by itself.
         */
        fun startsWithCar(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_START_ON_BOOT, true) ||
                PhoneProfiles.anyStartsWireless(context)

        /**
         * Syncs the auto-start-on-boot value to device-protected storage.
         * Call this whenever the user saves settings.
         */
        fun syncAutoStartOnBootToDeviceStorage(context: Context, enabled: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_START_ON_BOOT, enabled)
                    .apply()
            }
        }


        private const val KEY_AUTO_START_ON_SCREEN_ON = "auto-start-on-screen-on"

        /**
         * Reads auto-start-on-screen-on from device-protected storage (API 24+),
         * falling back to regular prefs on older devices.
         * Safe to call during locked boot when credential storage is unavailable.
         */
        fun isAutoStartOnScreenOnEnabled(context: Context): Boolean {
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
            return prefs.getBoolean(KEY_AUTO_START_ON_SCREEN_ON, false)
        }

        fun syncAutoStartOnScreenOnToDeviceStorage(context: Context, enabled: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_START_ON_SCREEN_ON, enabled)
                    .apply()
            }
        }

        private const val KEY_AUTO_START_ON_USB = "auto-start-on-usb"
        const val KEY_SCREEN_ORIENTATION = "screen-orientation"
        private const val KEY_LISTEN_FOR_USB_DEVICES = "listen-for-usb-devices"
        private const val KEY_AUTO_START_BT_MAC = "auto-start-bt-mac"
        private const val KEY_AUTO_START_BT_MACS = "auto-start-bt-macs"

        /**
         * Reads auto-start-on-usb from device-protected storage (API 24+),
         * falling back to regular prefs on older devices.
         * Safe to call during locked boot when credential storage is unavailable.
         */
        fun isAutoStartOnUsbEnabled(context: Context): Boolean {
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
            return prefs.getBoolean(KEY_AUTO_START_ON_USB, false)
        }

        fun syncAutoStartOnUsbToDeviceStorage(context: Context, enabled: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_START_ON_USB, enabled)
                    .apply()
            }
        }

        fun isListenForUsbDevicesEnabled(context: Context): Boolean {
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
            return prefs.getBoolean(KEY_LISTEN_FOR_USB_DEVICES, true) // Default is TRUE
        }

        fun syncListenForUsbDevicesToDeviceStorage(context: Context, enabled: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_LISTEN_FOR_USB_DEVICES, enabled)
                    .apply()
            }
        }


        fun setUsbAttachedActivityEnabled(context: Context, enabled: Boolean) {
            val component = ComponentName(context, UsbAttachedActivity::class.java)
            val newState = if (enabled)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (context.packageManager.getComponentEnabledSetting(component) != newState) {
                context.packageManager.setComponentEnabledSetting(
                    component, newState, PackageManager.DONT_KILL_APP
                )
            }
        }

        /**
         * Reads the Bluetooth auto-start MAC from device-protected storage (API 24+),
         * falling back to regular prefs on older devices.
         */
        fun getAutoStartBtMac(context: Context): String {
            val macs = getAutoStartBtMacs(context)
            if (macs.isNotEmpty()) {
                return macs.first()
            }
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
            return prefs.getString(KEY_AUTO_START_BT_MAC, "") ?: ""
        }

        fun syncAutoStartBtMacToDeviceStorage(context: Context, mac: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_AUTO_START_BT_MAC, mac)
                    .apply()
            }
        }

        fun getAutoStartBtMacs(context: Context): Set<String> {
            val prefs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
            } else {
                context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            }
            var macs = prefs.getStringSet(KEY_AUTO_START_BT_MACS, null)
            if (macs == null) {
                val legacyMac = prefs.getString(KEY_AUTO_START_BT_MAC, "") ?: ""
                macs = if (legacyMac.isNotEmpty()) setOf(legacyMac) else emptySet()
            }
            return macs
        }

        fun syncAutoStartBtMacsToDeviceStorage(context: Context, macs: Set<String>) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val deviceContext = context.createDeviceProtectedStorageContext()
                deviceContext.getSharedPreferences(DEVICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(KEY_AUTO_START_BT_MACS, macs)
                    .apply()
            }
        }

        val MicSampleRates = listOf(8000, 16000, 24000, 32000, 44100, 48000) // Changed to List

        fun getNextMicSampleRate(currentRate: Int): Int {
            val currentIndex = MicSampleRates.indexOf(currentRate)
            return if (currentIndex != -1 && currentIndex < MicSampleRates.size - 1) {
                MicSampleRates[currentIndex + 1]
            } else {
                MicSampleRates.first() // Loop back to first if at end or not found
            }
        }

        // NightMode is now an enum, so we can iterate its values directly
    }

    enum class ViewMode(val value: Int) {
        SURFACE(0),
        TEXTURE(1),
        GLES(2);

        companion object {
            private val map = values().associateBy(ViewMode::value)
            fun fromInt(value: Int) = map[value]
        }
    }

    enum class ScreenOrientation(val value: Int, val androidOrientation: Int) {
        SYSTEM(0, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER),
        AUTO(1, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR),
        LANDSCAPE(2, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
        LANDSCAPE_REVERSE(3, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
        PORTRAIT(4, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
        PORTRAIT_REVERSE(5, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT);

        companion object {
            private val map = values().associateBy(ScreenOrientation::value)
            fun fromInt(value: Int) = map[value]
        }
    }

    enum class FullscreenMode(val value: Int) {
        NONE(0),
        IMMERSIVE(1),
        /** Hide top / status bar; keep navigation (left) bar. */
        STATUS_ONLY(2),
        IMMERSIVE_WITH_NOTCH(3),
        /** Hide navigation (left) bar; keep top / status bar. */
        NAV_ONLY(4);

        companion object {
            private val map = values().associateBy(FullscreenMode::value)
            fun fromInt(value: Int) = map[value]

            /** Order shown in settings dialogs (not the same as [value] order). */
            val displayOrder = listOf(NONE, IMMERSIVE, STATUS_ONLY, NAV_ONLY, IMMERSIVE_WITH_NOTCH)
        }
    }

    enum class AppTheme(val value: Int) {
        AUTOMATIC(0),
        CLEAR(1),
        DARK(2),
        EXTREME_DARK(3),
        AUTO_SUNRISE(4),
        MANUAL_TIME(5),
        LIGHT_SENSOR(6),
        SCREEN_BRIGHTNESS(7),
        CAR_SIGNAL(8),
        LOCATION(9);

        companion object {
            private val map = values().associateBy(AppTheme::value)
            fun fromInt(value: Int) = map[value] ?: AUTOMATIC
        }
    }

    var monochromeIcons: Boolean
        get() = prefs.getBoolean("monochrome-icons", false)
        set(value) { prefs.edit().putBoolean("monochrome-icons", value).apply() }

    var useExtremeDarkMode: Boolean
        get() = prefs.getBoolean("use-extreme-dark-mode", false)
        set(value) { prefs.edit().putBoolean("use-extreme-dark-mode", value).apply() }

    var useGradientBackground: Boolean
        get() = prefs.getBoolean("use-gradient-background", false)
        set(value) { prefs.edit().putBoolean("use-gradient-background", value).apply() }

    var aaMonochromeEnabled: Boolean
        get() = prefs.getBoolean("aa-monochrome-enabled", false)
        set(value) { prefs.edit().putBoolean("aa-monochrome-enabled", value).apply() }

    var aaDesaturationLevel: Int
        get() = prefs.getInt("aa-desaturation-level", 100)
        set(value) { prefs.edit().putInt("aa-desaturation-level", value).apply() }

    var appTheme: AppTheme
        get() {
            val value = prefs.getInt("app-theme", 0)
            return AppTheme.fromInt(value) ?: AppTheme.AUTOMATIC
        }
        set(theme) {
            prefs.edit().putInt("app-theme", theme.value).apply()
        }

    var enableRotary: Boolean
        get() = prefs.getBoolean("enable-rotary", false)
        set(value) { prefs.edit().putBoolean("enable-rotary", value).apply() }

    var killOnDisconnect: Boolean
        get() = prefs.getBoolean("kill-on-disconnect", false)
        set(value) { prefs.edit().putBoolean("kill-on-disconnect", value).apply() }

    var autoEnableHotspot: Boolean
        // Default on; key renamed so existing installs pick up the new default too.
        get() = prefs.getBoolean(KEY_AUTO_ENABLE_HOTSPOT, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_ENABLE_HOTSPOT, value).apply() }

    var bluetoothManagerServiceName: String
        get() = prefs.getString("bluetooth-manager-service-name", "bluetooth_manager")!!
        set(value) = prefs.edit().putString("bluetooth-manager-service-name", value).apply()


    // Whether the Native AA handshake opens with a WifiVersionRequest (Type 4), as real head units
    // and the OEM ZLink app do, instead of going straight to WifiStartRequest.
    //
    // Off by default, deliberately: this is the only change on this route that alters what a unit
    // with a working setup puts on the wire, and the version it announces is a guess — no capture
    // of a real head unit's Type 4 has been decoded. A phone under test answered that guess with
    // status=-8 and completed the handshake anyway, so the exchange is survivable on at least one
    // Gearhead, but "survivable on one" is not a default. Left as an opt-in until a reporter whose
    // unit broke on Android Auto 17.4 confirms it helps, since fixing that is the only reason to
    // send it at all.
    var nativeWifiVersionExchange: Boolean
        get() = prefs.getBoolean("native-wifi-version-exchange", false)
        set(value) = prefs.edit().putBoolean("native-wifi-version-exchange", value).apply()

    // Manual fallback for dual-radio head units whose second radio isn't discoverable via
    // ServiceManager.listServices() at all. Empty = disabled (rely on automatic discovery only).
    var manualSecondaryBluetoothServiceName: String
        get() = prefs.getString("manual-secondary-bt-service-name", "")!!
        set(value) = prefs.edit().putString("manual-secondary-bt-service-name", value).apply()

    // Which interface hosts the head unit's access point. Empty = work it out from the interface
    // list. Worth having because every other implementation of this protocol either creates the AP
    // itself or is told the name: aa-proxy-rs has an `iface` setting, the Pi dongles pin wlan0 in
    // hostapd.conf, and ZLink carries an ap_NIC_name field. We are the only one reading an AP we
    // did not create, so we are the only one that has to guess.
    var hotspotInterface: String
        get() = prefs.getString("hotspot-interface", "")!!
        set(value) = prefs.edit().putString("hotspot-interface", value).apply()

    // Fallback for the head unit's own access point when SoftApCredentialsProvider cannot read
    // the live SoftAP config (locked-down / non-privileged installs). On the platform-signed MG4
    // car build the live name/passphrase are preferred whenever readable.
    var hotspotSsid: String
        get() = prefs.getString("hotspot-ssid", "")!!
        set(value) = prefs.edit().putString("hotspot-ssid", value).apply()

    var hotspotPassword: String
        get() = prefs.getString("hotspot-password", "")!!
        set(value) = prefs.edit().putString("hotspot-password", value).apply()

    // Set once this device has failed to bring its own access point back up after the app took it
    // down, which is the only way to find out that it cannot — no API answers the question in
    // advance. From then on a user exit leaves the hotspot alone; see UserExitHotspotPolicy.
    // Persisted rather than kept in memory because the answer is a property of the hardware and does
    // not change between runs, and the price of re-learning it is somebody's hotspot each time.
    var hotspotTeardownProvenUnsafe: Boolean
        get() = prefs.getBoolean("hotspot-teardown-proven-unsafe", false)
        set(value) = prefs.edit().putBoolean("hotspot-teardown-proven-unsafe", value).apply()

    var useLibusb: Boolean
        get() = prefs.getBoolean("use-libusb", false)
        set(value) = prefs.edit().putBoolean("use-libusb", value).apply()

}
