package com.mg4play.carplay.settings

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay
import com.mg4play.carplay.protocol.airplay.CarPlaySize
import com.mg4play.carplay.ui.CarPlayGestureRecognizer

/**
 * Persistent preferences for MG4Play, mirroring MG4Link's settings layout while exposing only
 * capabilities that MG4Play actually implements today.
 */
class Mg4PlaySettings(
    context: Context,
    private val clusterVideoOffProvider: () -> Boolean = {
        runCatching { FirmwareInfo.clusterVideoOff() }.getOrDefault(false)
    },
) {

    enum class MapTarget(val key: String) {
        CLUSTER("cluster"),
        DASH("dash");

        companion object {
            fun fromKey(raw: String?): MapTarget? =
                entries.firstOrNull { it.key == raw }
        }
    }

    enum class NightMode(val key: String) {
        CAR("car"),
        DAY("day"),
        NIGHT("night");

        companion object {
            fun fromKey(raw: String?): NightMode =
                entries.firstOrNull { it.key == raw } ?: CAR
        }
    }

    enum class FullscreenMode(val key: String) {
        IMMERSIVE("immersive"),
        NAV_ONLY("nav_only");

        companion object {
            fun fromKey(raw: String?): FullscreenMode =
                entries.firstOrNull { it.key == raw } ?: IMMERSIVE
        }
    }

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ── Connection & Wi-Fi ───────────────────────────────────────────────────

    var wirelessEnabled: Boolean
        get() = prefs.getBoolean(KEY_WIRELESS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WIRELESS_ENABLED, value).apply()

    var autoConnectOnBluetooth: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT_BT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT_BT, value).apply()

    /** 0 = Auto (least-busy of 36/40/44/48), or an explicit 5 GHz channel in 36..48. */
    var wifiChannel: Int
        get() {
            val saved = prefs.getInt(KEY_WIFI_CHANNEL, 0)
            return if (saved == 0 || saved in ALLOWED_WIFI_CHANNELS) saved else 0
        }
        set(value) {
            val safe = if (value == 0 || value in ALLOWED_WIFI_CHANNELS) value else 0
            prefs.edit().putInt(KEY_WIFI_CHANNEL, safe).apply()
        }

    /** Last auto-selected 5 GHz channel (36/40/44/48). */
    var wifiAutoChannel: Int
        get() {
            val saved = prefs.getInt(KEY_WIFI_AUTO_CHANNEL, DEFAULT_WIFI_CHANNEL)
            return if (saved in ALLOWED_WIFI_CHANNELS) saved else DEFAULT_WIFI_CHANNEL
        }
        set(value) {
            val safe = if (value in ALLOWED_WIFI_CHANNELS) value else DEFAULT_WIFI_CHANNEL
            prefs.edit().putInt(KEY_WIFI_AUTO_CHANNEL, safe).apply()
        }

    /** Delay (seconds) after disconnect before restoring a paused car Wi-Fi station. */
    var stationRestoreDelaySeconds: Int
        get() {
            val saved = prefs.getInt(KEY_STATION_RESTORE_DELAY, DEFAULT_STATION_RESTORE_DELAY_SEC)
            return if (saved in ALLOWED_STATION_RESTORE_DELAYS) saved else DEFAULT_STATION_RESTORE_DELAY_SEC
        }
        set(value) {
            val safe = if (value in ALLOWED_STATION_RESTORE_DELAYS) value else DEFAULT_STATION_RESTORE_DELAY_SEC
            prefs.edit().putInt(KEY_STATION_RESTORE_DELAY, safe).apply()
        }

    // ── Display & Gestures ───────────────────────────────────────────────────

    var uiSize: CarPlaySize
        get() = CarPlaySize.fromWidthMillimeters(
            prefs.getInt(KEY_UI_SIZE_MM, CarPlaySize.DEFAULT.widthMillimeters),
        )
        set(value) = prefs.edit().putInt(KEY_UI_SIZE_MM, value.widthMillimeters).apply()

    var nightMode: NightMode
        get() = NightMode.fromKey(prefs.getString(KEY_NIGHT_MODE, NightMode.CAR.key))
        set(value) = prefs.edit().putString(KEY_NIGHT_MODE, value.key).apply()

    var fullscreenMode: FullscreenMode
        get() = FullscreenMode.fromKey(prefs.getString(KEY_FULLSCREEN_MODE, FullscreenMode.IMMERSIVE.key))
        set(value) = prefs.edit().putString(KEY_FULLSCREEN_MODE, value.key).apply()

    var rightHandDrive: Boolean
        get() = prefs.getBoolean(KEY_RIGHT_HAND_DRIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_RIGHT_HAND_DRIVE, value).apply()

    /** When true, leaves the top edge to the car's own pull-down instead of MG4Dash/2-finger swipe. */
    var carPullDownOverCarPlay: Boolean
        get() = prefs.getBoolean(KEY_CAR_PULL_DOWN, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CAR_PULL_DOWN, value).apply()
            publishCarPullDownGlobal(value)
        }

    /** Publishes the current [carPullDownOverCarPlay] flag to `Settings.Global` for MG4Dash. */
    fun syncCarPullDownGlobal() {
        publishCarPullDownGlobal(carPullDownOverCarPlay)
    }

    private fun publishCarPullDownGlobal(enabled: Boolean) {
        try {
            Settings.Global.putInt(
                appContext.contentResolver,
                GLOBAL_CAR_PULL_DOWN,
                if (enabled) 1 else 0,
            )
        } catch (_: SecurityException) {
            // Non-system builds (phone flavor) lack WRITE_SECURE_SETTINGS.
        } catch (_: Exception) {
            // Ignore on restricted environments.
        }
    }

    // ── Extra Map & Instrument Cluster ───────────────────────────────────────

    var clusterMapEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLUSTER_MAP, false)
        set(value) = prefs.edit().putBoolean(KEY_CLUSTER_MAP, value).apply()

    /**
     * Where the extra map is shown: MG4 instrument cluster (`display 1`) or an external launcher
     * tile (such as MG4Dash). Defaults to [MapTarget.DASH] on head units without cluster video
     * (e.g. SWI69 / SWI131) and [MapTarget.CLUSTER] elsewhere, until the user chooses explicitly.
     */
    var mapTarget: MapTarget
        get() = MapTarget.fromKey(prefs.getString(KEY_MAP_TARGET, null))
            ?: defaultMapTarget(clusterVideoOffProvider())
        set(value) = prefs.edit().putString(KEY_MAP_TARGET, value.key).apply()

    /** Width (pixels) of the external launcher tile lent via `CarPlayProjectionTileService`; 0 if unknown. */
    var tileWidth: Int
        get() = prefs.getInt(KEY_TILE_WIDTH, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_TILE_WIDTH, value.coerceAtLeast(0)).apply()

    /** Height (pixels) of the external launcher tile lent via `CarPlayProjectionTileService`; 0 if unknown. */
    var tileHeight: Int
        get() = prefs.getInt(KEY_TILE_HEIGHT, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_TILE_HEIGHT, value.coerceAtLeast(0)).apply()

    /** Atomically persists positive tile dimensions reported by MG4Dash on `TX_ATTACH`. */
    fun setTileSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (tileWidth == width && tileHeight == height) return
        prefs.edit()
            .putInt(KEY_TILE_WIDTH, width)
            .putInt(KEY_TILE_HEIGHT, height)
            .apply()
    }

    var clusterMapContent: CarPlayClusterDisplay.Content
        get() {
            val saved = prefs.getString(KEY_CLUSTER_MAP_CONTENT, CarPlayClusterDisplay.Content.MAP.name)
            return CarPlayClusterDisplay.Content.entries.firstOrNull { it.name == saved }
                ?: CarPlayClusterDisplay.Content.MAP
        }
        set(value) = prefs.edit().putString(KEY_CLUSTER_MAP_CONTENT, value.name).apply()

    var clusterEdgeFade: Boolean
        get() = prefs.getBoolean(KEY_CLUSTER_EDGE_FADE, true)
        set(value) = prefs.edit().putBoolean(KEY_CLUSTER_EDGE_FADE, value).apply()

    var clusterMediaEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLUSTER_MEDIA, false)
        set(value) = prefs.edit().putBoolean(KEY_CLUSTER_MEDIA, value).apply()

    // ── Vehicle / EV Telemetry ───────────────────────────────────────────────

    var evTelemetryEnabled: Boolean
        get() = prefs.getBoolean(KEY_EV_TELEMETRY, true)
        set(value) = prefs.edit().putBoolean(KEY_EV_TELEMETRY, value).apply()

    // ── Settings UI ──────────────────────────────────────────────────────────

    var showAdvancedSettings: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ADVANCED, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ADVANCED, value).apply()

    fun resetToDefaults(): Int {
        val count = prefs.all.size
        prefs.edit().clear().apply()
        publishCarPullDownGlobal(false)
        return count
    }

    companion object {
        const val PREFS_NAME = "mg4play_settings"
        const val GLOBAL_CAR_PULL_DOWN = CarPlayGestureRecognizer.GLOBAL_CARPLAY_CAR_PULLDOWN

        val ALLOWED_WIFI_CHANNELS = listOf(36, 40, 44, 48)
        const val DEFAULT_WIFI_CHANNEL = 36

        val ALLOWED_STATION_RESTORE_DELAYS = listOf(10, 30, 60, 120, 300)
        const val DEFAULT_STATION_RESTORE_DELAY_SEC = 60

        fun defaultMapTarget(clusterVideoOff: Boolean): MapTarget =
            if (clusterVideoOff) MapTarget.DASH else MapTarget.CLUSTER

        private const val KEY_WIRELESS_ENABLED = "wireless_enabled"
        private const val KEY_AUTO_CONNECT_BT = "auto_connect_bt"
        private const val KEY_WIFI_CHANNEL = "wifi_channel"
        private const val KEY_WIFI_AUTO_CHANNEL = "wifi_auto_channel"
        private const val KEY_STATION_RESTORE_DELAY = "station_restore_delay_sec"
        private const val KEY_UI_SIZE_MM = "ui_size_mm"
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_FULLSCREEN_MODE = "fullscreen_mode"
        private const val KEY_RIGHT_HAND_DRIVE = "right_hand_drive"
        private const val KEY_CAR_PULL_DOWN = "car_pull_down"
        private const val KEY_CLUSTER_MAP = "cluster_map"
        private const val KEY_MAP_TARGET = "map_target"
        private const val KEY_TILE_WIDTH = "tile_width"
        private const val KEY_TILE_HEIGHT = "tile_height"
        private const val KEY_CLUSTER_MAP_CONTENT = "cluster_map_content"
        private const val KEY_CLUSTER_EDGE_FADE = "cluster_edge_fade"
        private const val KEY_CLUSTER_MEDIA = "cluster_media"
        private const val KEY_EV_TELEMETRY = "ev_telemetry"
        private const val KEY_SHOW_ADVANCED = "show_advanced"
    }
}
