package com.mg4play.carplay.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.FirmwareInfo
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.R
import com.mg4play.carplay.hud.CarPlayProjectionTileService
import com.mg4play.carplay.logging.Mg4PlayLog
import com.mg4play.carplay.mfi.MfiSelfCheckResult
import com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay
import com.mg4play.carplay.protocol.airplay.CarPlaySize
import com.mg4play.carplay.session.Mg4PlayController
import com.mg4play.carplay.session.Mg4PlayUiState
import com.mg4play.carplay.session.Mg4SoftApManager
import java.lang.ref.WeakReference
import com.mg4play.carplay.settings.Mg4PlaySettings
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * MG4Play settings UI, matching MG4Link's `DaSettingsActivity` automotive dark design:
 * left vertical tab rail (340 dp) with back button and bottom-left Advanced switch,
 * right scrollable list of large rounded cards. Exposes only real implemented MG4Play options.
 */
class Mg4PlaySettingsActivity : AppCompatActivity() {

    enum class SettingsChange {
        CONNECTION,
        WIFI_CHANNEL,
        DISPLAY,
        NIGHT_MODE,
        FULLSCREEN,
        CLUSTER,
        EV_TELEMETRY,
        RESET,
    }

    private enum class Tab(val id: Int, @StringRes val label: Int, @DrawableRes val icon: Int) {
        CONNECTION(TAB_CONNECTION, R.string.mpset_tab_connection, R.drawable.ic_wifi),
        DISPLAY(TAB_DISPLAY, R.string.mpset_tab_display, R.drawable.ic_display),
        CLUSTER(TAB_CLUSTER, R.string.mpset_tab_cluster, R.drawable.ic_cluster),
        VEHICLE(TAB_VEHICLE, R.string.mpset_tab_vehicle, R.drawable.ic_car),
        ABOUT(TAB_ABOUT, R.string.mpset_tab_about, R.drawable.ic_info),
    }

    private lateinit var settings: Mg4PlaySettings
    private lateinit var tabBox: LinearLayout
    private lateinit var list: LinearLayout
    private var selectedTab: Tab = Tab.CONNECTION
    private var tileLenderInstalled: Boolean = false
    private var lastRenderedMfi: MfiSelfCheckResult? = null
    private var batteryValueView: TextView? = null
    private val batteryExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4play-settings-battery").apply { isDaemon = true }
    }

    private val batteryRecheck = Runnable {
        if (!isFinishing && !isDestroyed && selectedTab == Tab.VEHICLE) {
            refreshBatteryAsync()
        }
    }

    private val stateListener: (Mg4PlayUiState) -> Unit = { state ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed && selectedTab == Tab.ABOUT && state.mfiResult != lastRenderedMfi) {
                showTab(Tab.ABOUT)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveFullscreen(window)
        setContentView(R.layout.mg4play_settings)

        settings = Mg4PlaySettings(this)
        tileLenderInstalled = CarPlayProjectionTileService.lenderInstalled(packageManager, packageName)
        tabBox = findViewById(R.id.settings_tabs)
        list = findViewById(R.id.settings_list)

        findViewById<View>(R.id.settings_back).setOnClickListener { finish() }

        val advancedSwitch = findViewById<MaterialSwitch>(R.id.settings_advanced_switch)
        fun onOff(@ColorRes on: Int, @ColorRes off: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ContextCompat.getColor(this, on), ContextCompat.getColor(this, off)),
        )
        advancedSwitch.thumbTintList = onOff(R.color.da_background, R.color.da_muted)
        advancedSwitch.trackTintList = onOff(R.color.da_accent, R.color.da_surface)
        advancedSwitch.trackDecorationTintList = onOff(R.color.da_accent, R.color.da_border)
        advancedSwitch.isChecked = settings.showAdvancedSettings
        advancedSwitch.setOnCheckedChangeListener { _, on ->
            settings.showAdvancedSettings = on
            showTab(selectedTab)
        }
        findViewById<View>(R.id.settings_advanced).setOnClickListener { advancedSwitch.toggle() }

        val requestedId = savedInstanceState?.getInt(KEY_TAB, lastTabId)
            ?: intent.getIntExtra(EXTRA_TAB, lastTabId)
        selectedTab = resolveVisibleTab(requestedId)
        showTab(selectedTab)
    }

    override fun onStart() {
        super.onStart()
        Mg4PlayController.addStateListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen(window)
        val lenderNow = CarPlayProjectionTileService.lenderInstalled(packageManager, packageName)
        val lenderChanged = lenderNow != tileLenderInstalled
        tileLenderInstalled = lenderNow
        if (lenderChanged || selectedTab == Tab.CLUSTER || selectedTab == Tab.VEHICLE || selectedTab == Tab.ABOUT) {
            showTab(selectedTab)
        }
    }

    override fun onStop() {
        Mg4PlayController.removeStateListener(stateListener)
        list.removeCallbacks(batteryRecheck)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen(window)
    }

    override fun onDestroy() {
        list.removeCallbacks(batteryRecheck)
        batteryValueView = null
        batteryExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, selectedTab.id)
    }

    private fun isClusterTabVisible(): Boolean {
        val clusterVideoOff = runCatching { FirmwareInfo.clusterVideoOff() }.getOrDefault(false)
        return !clusterVideoOff || tileLenderInstalled || settings.clusterMapEnabled || settings.clusterMediaEnabled
    }

    private fun visibleTabs(): List<Tab> =
        Tab.entries.filter { it != Tab.CLUSTER || isClusterTabVisible() }

    private fun resolveVisibleTab(tabId: Int): Tab {
        val tabs = visibleTabs()
        return tabs.firstOrNull { it.id == tabId } ?: tabs.first()
    }

    private fun showTab(tab: Tab) {
        val tabs = visibleTabs()
        val active = if (tab in tabs) tab else tabs.first()
        selectedTab = active
        lastTabId = active.id
        list.removeCallbacks(batteryRecheck)
        buildTabs(tabs, active)
        list.removeAllViews()
        when (active) {
            Tab.CONNECTION -> connectionTab()
            Tab.DISPLAY -> displayTab()
            Tab.CLUSTER -> clusterTab()
            Tab.VEHICLE -> vehicleTab()
            Tab.ABOUT -> aboutTab()
        }
        dropEmptySections()
    }

    private fun buildTabs(tabs: List<Tab>, active: Tab) {
        tabBox.removeAllViews()
        val accent = ContextCompat.getColor(this, R.color.da_accent)
        val text = ContextCompat.getColor(this, R.color.da_text)
        tabs.forEach { tab ->
            val view = layoutInflater.inflate(R.layout.mg4play_settings_tab, tabBox, false)
            val selected = tab == active
            view.findViewById<ImageView>(R.id.tab_icon).apply {
                setImageResource(tab.icon)
                if (selected) imageTintList = ColorStateList.valueOf(accent)
            }
            view.findViewById<TextView>(R.id.tab_label).apply {
                setText(tab.label)
                if (selected) setTextColor(text)
            }
            if (selected) view.setBackgroundResource(R.drawable.mg4play_tab_selected)
            view.setOnClickListener { if (tab != selectedTab) showTab(tab) }
            tabBox.addView(view)
        }
    }

    private fun dropEmptySections() {
        var i = list.childCount - 1
        var below = false
        while (i >= 0) {
            val child = list.getChildAt(i)
            if (child.tag == SECTION_TAG) {
                if (!below) list.removeViewAt(i)
                below = false
            } else {
                below = true
            }
            i--
        }
    }

    // ── Tab 1: Connection ────────────────────────────────────────────────────

    private fun connectionTab() {
        val advanced = settings.showAdvancedSettings
        val wireless = settings.wirelessEnabled

        section(R.string.mpset_section_connection)
        row(R.string.mpset_wireless, R.string.mpset_wireless_summary, yesNo(wireless) { on ->
            settings.wirelessEnabled = on
            notifySettingsApplied(SettingsChange.CONNECTION)
            showTab(selectedTab)
        })

        if (wireless) {
            row(
                R.string.mpset_auto_connect_bt,
                R.string.mpset_auto_connect_bt_summary,
                yesNo(settings.autoConnectOnBluetooth) { on ->
                    settings.autoConnectOnBluetooth = on
                    notifySettingsApplied(SettingsChange.CONNECTION)
                },
            )
        }

        if (advanced && wireless) {
            section(R.string.mpset_section_car_wifi)
            wifiChannelRow()

            val delays = Mg4PlaySettings.ALLOWED_STATION_RESTORE_DELAYS
            val delayLabels = listOf("10 s", "30 s", "1 min", "2 min", "5 min")
            val selectedDelay = delays.indexOf(settings.stationRestoreDelaySeconds).takeIf { it >= 0 } ?: 2
            row(
                R.string.mpset_station_delay,
                R.string.mpset_station_delay_summary,
                choices(delayLabels, selectedDelay) { idx ->
                    settings.stationRestoreDelaySeconds = delays[idx]
                    notifySettingsApplied(SettingsChange.CONNECTION)
                },
            )
        }
    }

    private fun wifiChannelRow() {
        val channels = listOf(0) + Mg4PlaySettings.ALLOWED_WIFI_CHANNELS
        val title = getString(R.string.mpset_wifi_channel)
        val titleText: CharSequence = if (settings.wifiChannel == 0) {
            val active = Mg4SoftApManager.configuredChannel(this).toString()
            SpannableString("$title  $active").apply {
                setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(this@Mg4PlaySettingsActivity, R.color.da_muted)),
                    title.length,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } else {
            title
        }
        val labels = listOf(getString(R.string.mpset_auto)) + Mg4PlaySettings.ALLOWED_WIFI_CHANNELS.map { it.toString() }
        val selected = channels.indexOf(settings.wifiChannel).takeIf { it >= 0 } ?: 0
        rowText(
            titleText,
            getString(R.string.mpset_wifi_channel_summary),
            choices(labels, selected) { idx ->
                settings.wifiChannel = channels[idx]
                notifySettingsApplied(SettingsChange.WIFI_CHANNEL)
                showTab(selectedTab)
            },
        )
    }

    // ── Tab 2: Display ───────────────────────────────────────────────────────

    private fun displayTab() {
        val advanced = settings.showAdvancedSettings
        val sessionActive = isSessionActive()

        section(R.string.mpset_section_display)

        val sizes = listOf(CarPlaySize.SMALL, CarPlaySize.MEDIUM, CarPlaySize.LARGE)
        val sizeLabels = listOf(
            getString(R.string.mpset_size_small),
            getString(R.string.mpset_size_normal),
            getString(R.string.mpset_size_large),
        )
        val selectedSize = sizes.indexOf(settings.uiSize).takeIf { it >= 0 } ?: 1
        row(
            R.string.mpset_ui_size,
            if (sessionActive) R.string.mpset_ui_size_summary_reconnect else R.string.mpset_ui_size_summary,
            choices(sizeLabels, selectedSize) { idx ->
                settings.uiSize = sizes[idx]
                markReconnectIfActive()
                notifySettingsApplied(SettingsChange.DISPLAY)
            },
        )

        val nightModes = listOf(
            Mg4PlaySettings.NightMode.CAR,
            Mg4PlaySettings.NightMode.DAY,
            Mg4PlaySettings.NightMode.NIGHT,
        )
        val nightLabels = listOf(
            getString(R.string.mpset_night_car),
            getString(R.string.mpset_night_day),
            getString(R.string.mpset_night_night),
        )
        val selectedNight = nightModes.indexOf(settings.nightMode).takeIf { it >= 0 } ?: 0
        row(
            R.string.mpset_night_mode,
            R.string.mpset_night_mode_summary,
            choices(nightLabels, selectedNight) { idx ->
                settings.nightMode = nightModes[idx]
                notifySettingsApplied(SettingsChange.NIGHT_MODE)
            },
        )

        val fullscreenModes = listOf(
            Mg4PlaySettings.FullscreenMode.IMMERSIVE,
            Mg4PlaySettings.FullscreenMode.NAV_ONLY,
        )
        val fullscreenLabels = listOf(
            getString(R.string.mpset_fullscreen_whole),
            getString(R.string.mpset_fullscreen_car_bar),
        )
        val selectedFullscreen = fullscreenModes.indexOf(settings.fullscreenMode).takeIf { it >= 0 } ?: 0
        row(
            R.string.mpset_fullscreen,
            R.string.mpset_fullscreen_summary,
            choices(fullscreenLabels, selectedFullscreen) { idx ->
                settings.fullscreenMode = fullscreenModes[idx]
                notifySettingsApplied(SettingsChange.FULLSCREEN)
            },
        )

        if (advanced) {
            row(
                R.string.mpset_car_pulldown,
                R.string.mpset_car_pulldown_summary,
                yesNo(settings.carPullDownOverCarPlay) { on ->
                    settings.carPullDownOverCarPlay = on
                    notifySettingsApplied(SettingsChange.DISPLAY)
                },
            )
            row(
                R.string.mpset_rhd,
                R.string.mpset_rhd_summary,
                yesNo(settings.rightHandDrive) { on ->
                    settings.rightHandDrive = on
                    markReconnectIfActive()
                    notifySettingsApplied(SettingsChange.DISPLAY)
                },
            )
        }
    }

    // ── Tab 3: Navigation / Cluster ──────────────────────────────────────────

    private fun clusterTab() {
        val advanced = settings.showAdvancedSettings
        val clusterVideoOff = runCatching { FirmwareInfo.clusterVideoOff() }.getOrDefault(false)
        val clusterMap = settings.clusterMapEnabled
        val showExtraMap = !clusterVideoOff || tileLenderInstalled || clusterMap
        val showClusterMedia = !clusterVideoOff || settings.clusterMediaEnabled

        if (showExtraMap) {
            section(R.string.mpset_section_extra_map)
            row(
                R.string.mpset_extra_map,
                R.string.mpset_extra_map_summary,
                yesNo(clusterMap) { on ->
                    settings.clusterMapEnabled = on
                    markReconnectIfActive()
                    notifySettingsApplied(SettingsChange.CLUSTER)
                    showTab(selectedTab)
                },
            )

            if (clusterMap) {
                val currentTarget = settings.mapTarget
                val currentTargetUnavailable =
                    (currentTarget == Mg4PlaySettings.MapTarget.CLUSTER && clusterVideoOff) ||
                        (currentTarget == Mg4PlaySettings.MapTarget.DASH && !tileLenderInstalled)
                if ((!clusterVideoOff && tileLenderInstalled) || currentTargetUnavailable) {
                    val targets = listOf(
                        Mg4PlaySettings.MapTarget.CLUSTER,
                        Mg4PlaySettings.MapTarget.DASH,
                    )
                    val targetLabels = listOf(
                        getString(R.string.mpset_map_target_cluster),
                        getString(R.string.mpset_map_target_dash),
                    )
                    val selectedTarget = targets.indexOf(currentTarget).takeIf { it >= 0 } ?: 0
                    row(
                        R.string.mpset_map_target,
                        R.string.mpset_map_target_summary,
                        choices(targetLabels, selectedTarget) { idx ->
                            settings.mapTarget = targets[idx]
                            markReconnectIfActive()
                            notifySettingsApplied(SettingsChange.CLUSTER)
                            showTab(selectedTab)
                        },
                    )
                }

                val contents = listOf(
                    CarPlayClusterDisplay.Content.MAP,
                    CarPlayClusterDisplay.Content.TURN_CARD,
                    CarPlayClusterDisplay.Content.INSTRUMENTS,
                )
                val contentLabels = listOf(
                    getString(R.string.mpset_cluster_content_map),
                    getString(R.string.mpset_cluster_content_turn),
                    getString(R.string.mpset_cluster_content_both),
                )
                val selectedContent = contents.indexOf(settings.clusterMapContent).takeIf { it >= 0 } ?: 0
                row(
                    R.string.mpset_cluster_content,
                    R.string.mpset_cluster_content_summary,
                    choices(contentLabels, selectedContent) { idx ->
                        settings.clusterMapContent = contents[idx]
                        markReconnectIfActive()
                        notifySettingsApplied(SettingsChange.CLUSTER)
                    },
                )

                if (advanced && !clusterVideoOff && currentTarget == Mg4PlaySettings.MapTarget.CLUSTER) {
                    row(
                        R.string.mpset_cluster_edge_fade,
                        R.string.mpset_cluster_edge_fade_summary,
                        yesNo(settings.clusterEdgeFade) { on ->
                            settings.clusterEdgeFade = on
                            notifySettingsApplied(SettingsChange.CLUSTER)
                        },
                    )
                }
            }
        }

        if (showClusterMedia) {
            section(R.string.mpset_section_cluster_media)
            row(
                R.string.mpset_cluster_media,
                R.string.mpset_cluster_media_summary,
                yesNo(settings.clusterMediaEnabled) { on ->
                    settings.clusterMediaEnabled = on
                    notifySettingsApplied(SettingsChange.CLUSTER)
                    showTab(selectedTab)
                },
            )
        }
    }

    // ── Tab 4: Vehicle ───────────────────────────────────────────────────────

    private fun vehicleTab() {
        section(R.string.mpset_section_vehicle)

        val valueView = value(
            text = getString(R.string.mpset_battery_waiting),
            color = ContextCompat.getColor(this, R.color.da_muted),
        ) as TextView
        batteryValueView = valueView
        row(
            R.string.mpset_battery_live_title,
            R.string.mpset_battery_live_summary,
            valueView,
        )
        refreshBatteryAsync()

        row(
            R.string.mpset_ev_telemetry,
            R.string.mpset_ev_telemetry_summary,
            yesNo(settings.evTelemetryEnabled) { on ->
                settings.evTelemetryEnabled = on
                markReconnectIfActive()
                notifySettingsApplied(SettingsChange.EV_TELEMETRY)
            },
        )
    }

    private fun refreshBatteryAsync() {
        val target = batteryValueView ?: return
        runCatching {
            batteryExecutor.execute {
                val summary = readLiveBatterySummary()
                runOnUiThread {
                    if (isFinishing || isDestroyed || batteryValueView !== target) return@runOnUiThread
                    if (summary != null) {
                        target.text = summary
                        target.setTextColor(ContextCompat.getColor(this, R.color.da_accent))
                    } else {
                        target.text = getString(R.string.mpset_battery_waiting)
                        target.setTextColor(ContextCompat.getColor(this, R.color.da_muted))
                        list.removeCallbacks(batteryRecheck)
                        list.postDelayed(batteryRecheck, BATTERY_RECHECK_MS)
                    }
                }
            }
        }
    }

    private fun readLiveBatterySummary(): String? {
        val soc = runCatching { EVHardware.getBatterySocPercent() }.getOrNull()
            ?.takeIf { it.isFinite() && it in 0f..100f }
        val rangeKm = runCatching { EVHardware.getRemainingRangeKm() }.getOrNull()
            ?.takeIf { it >= 0 }
        val energyKwh = runCatching { EVHardware.getBatteryEnergyKwh() }.getOrNull()
            ?.takeIf { it.isFinite() && it >= 0f }
        val capacityKwh = runCatching { EVHardware.getBatteryCapacityKwh() }.getOrNull()
            ?.takeIf { it.isFinite() && it > 0f }

        val parts = ArrayList<String>(3)
        if (soc != null) {
            parts += getString(R.string.mpset_battery_soc_value, soc.roundToInt())
        }
        if (rangeKm != null) {
            parts += getString(R.string.mpset_battery_range_value, rangeKm)
        }
        when {
            energyKwh != null && capacityKwh != null ->
                parts += getString(R.string.mpset_battery_energy_pair, energyKwh, capacityKwh)
            energyKwh != null ->
                parts += getString(R.string.mpset_battery_energy_single, energyKwh)
            capacityKwh != null ->
                parts += getString(R.string.mpset_battery_energy_single, capacityKwh)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    // ── Tab 5: About ─────────────────────────────────────────────────────────

    private fun aboutTab() {
        section(R.string.mpset_section_gestures)
        row(R.string.mpset_gesture_menu_pull_title, R.string.mpset_gesture_menu_pull_summary)
        row(R.string.mpset_gesture_top_home_title, R.string.mpset_gesture_top_home_summary)
        row(R.string.mpset_gesture_side_home_title, R.string.mpset_gesture_side_home_summary)
        row(R.string.mpset_gesture_exit_menu_title, R.string.mpset_gesture_exit_menu_summary)
        row(R.string.mpset_gesture_fullscreen_title, R.string.mpset_gesture_fullscreen_summary)
        row(R.string.mpset_gesture_disconnect_title, R.string.mpset_gesture_disconnect_summary)

        section(R.string.mpset_section_about)
        rowText(
            getString(R.string.mpset_version_title),
            "",
            value(BuildConfig.VERSION_NAME),
        )

        val firmware = runCatching { FirmwareInfo.getGeneration().name }.getOrDefault("UNKNOWN")
        rowText(
            getString(R.string.mpset_firmware_title),
            "",
            value(firmware),
        )

        val mfi = Mg4PlayController.currentState.mfiResult
        lastRenderedMfi = mfi
        val (mfiSummary, mfiBadge, mfiColor) = when {
            mfi == null -> Triple(
                getString(R.string.status_mfi_checking),
                getString(R.string.mpset_mfi_badge_checking),
                ContextCompat.getColor(this, R.color.da_muted),
            )
            mfi.ok -> Triple(
                getString(
                    R.string.status_mfi_ok,
                    mfi.chipDescription,
                    mfi.certificateBytes,
                    mfi.signLatencyMs,
                ),
                getString(R.string.mpset_mfi_badge_ok),
                COLOR_STATUS_OK,
            )
            else -> Triple(
                getString(
                    R.string.status_mfi_unavailable,
                    mfi.error ?: getString(R.string.mpset_mfi_error_unknown),
                ),
                getString(R.string.mpset_mfi_badge_unavailable),
                COLOR_STATUS_WARN,
            )
        }
        rowText(
            getString(R.string.mpset_mfi_title),
            mfiSummary,
            value(mfiBadge, mfiColor),
        )

        section(R.string.mpset_section_logs)
        lateinit var exportBtn: MaterialButton
        exportBtn = button(getString(R.string.mpset_export_logs_button)) {
            runLogExport(exportBtn)
        }
        row(
            R.string.mpset_export_logs_title,
            R.string.mpset_export_logs_summary,
            exportBtn,
        )

        section(R.string.mpset_section_reset)
        row(
            R.string.mpset_reset_title,
            R.string.mpset_reset_summary,
            button(getString(R.string.mpset_reset_button), danger = true) { confirmReset() },
        )
    }

    private fun runLogExport(exportButton: MaterialButton) {
        exportButton.isEnabled = false
        exportButton.text = getString(R.string.mpset_export_logs_busy)
        val state = Mg4PlayController.currentState
        val stateSummary = buildString {
            append("phase=").append(state.phase)
            append(" wireless=").append(state.wireless)
            append(" videoActive=").append(state.videoActive)
            append(" port=").append(state.airPlayPort)
            append(" aaActive=").append(state.androidAutoActive)
            state.mfiResult?.let {
                append(" mfiOk=").append(it.ok)
                append(" mfiCertBytes=").append(it.certificateBytes)
                append(" mfiSignMs=").append(it.signLatencyMs)
                it.error?.let { err -> append(" mfiErr=").append(err) }
            }
            if (state.networkSummary.isNotBlank()) {
                append(" net=").append(state.networkSummary)
            }
        }
        val activityRef = WeakReference(this)
        val buttonRef = WeakReference(exportButton)
        Thread({
            val appCtx = activityRef.get()?.applicationContext ?: return@Thread
            val result = Mg4PlayLog.exportLog(appCtx, extraState = stateSummary)
            val activity = activityRef.get() ?: return@Thread
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                buttonRef.get()?.let { btn ->
                    btn.isEnabled = true
                    btn.text = activity.getString(R.string.mpset_export_logs_button)
                }
                val message = when {
                    !result.ok -> activity.getString(
                        R.string.mpset_export_logs_failed,
                        result.error ?: activity.getString(R.string.mpset_mfi_error_unknown),
                    )
                    result.destination == Mg4PlayLog.Destination.USB ->
                        activity.getString(R.string.mpset_export_logs_done_usb, result.path)
                    result.destination == Mg4PlayLog.Destination.DOWNLOADS ->
                        activity.getString(R.string.mpset_export_logs_done_downloads, result.path)
                    else ->
                        activity.getString(R.string.mpset_export_logs_done_internal, result.path)
                }
                MaterialAlertDialogBuilder(activity, R.style.Theme_MG4Play_DarkAlertDialog)
                    .setTitle(R.string.mpset_export_logs_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.mpset_export_logs_ok, null)
                    .showLarge()
            }
        }, "mg4play-log-export").apply {
            isDaemon = true
            start()
        }
    }

    private fun confirmReset() {
        MaterialAlertDialogBuilder(this, R.style.Theme_MG4Play_DarkAlertDialog)
            .setTitle(R.string.mpset_reset_confirm_title)
            .setMessage(R.string.mpset_reset_confirm_message)
            .setPositiveButton(R.string.mpset_reset_button) { _, _ ->
                settings.resetToDefaults()
                markReconnectIfActive()
                notifySettingsApplied(SettingsChange.RESET)
                Toast.makeText(this, R.string.mpset_reset_done, Toast.LENGTH_LONG).show()
                recreate()
            }
            .setNegativeButton(R.string.mpset_cancel, null)
            .showLarge()
    }

    // ── Shared row & widget builders ─────────────────────────────────────────

    private fun isSessionActive(): Boolean =
        Mg4PlayController.currentState.phase != ProjectionCoexistenceContract.PHASE_IDLE

    private fun markReconnectIfActive() {
        if (isSessionActive()) reconnectNeeded = true
    }

    private fun notifySettingsApplied(change: SettingsChange) {
        runCatching { onSettingsApplied?.invoke(change) }
    }

    private fun section(@StringRes title: Int) {
        list.addView(TextView(this).apply {
            tag = SECTION_TAG
            text = getString(title)
            textSize = 17f
            isAllCaps = true
            letterSpacing = 0.08f
            setTextColor(ContextCompat.getColor(context, R.color.da_accent))
            setPadding(dp(12), dp(26), dp(12), dp(8))
        })
    }

    private fun row(@StringRes title: Int, @StringRes summary: Int, control: View? = null) =
        rowText(getString(title), getString(summary), control)

    private fun rowText(title: CharSequence, summary: String, control: View? = null) {
        val v = layoutInflater.inflate(R.layout.mg4play_settings_row, list, false)
        v.findViewById<TextView>(R.id.row_title).text = title
        v.findViewById<TextView>(R.id.row_summary).apply {
            text = summary
            visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        }
        val controlHolder = v.findViewById<FrameLayout>(R.id.row_control)
        if (control != null) {
            controlHolder.visibility = View.VISIBLE
            controlHolder.addView(control)
        } else {
            controlHolder.visibility = View.GONE
        }
        list.addView(v)
    }

    private fun yesNo(on: Boolean, onChange: (Boolean) -> Unit): View =
        choices(listOf(getString(R.string.mpset_no), getString(R.string.mpset_yes)), if (on) 1 else 0) {
            onChange(it == 1)
        }

    private fun choices(labels: List<CharSequence>, selected: Int, onChange: (Int) -> Unit): View {
        val accent = ContextCompat.getColor(this, R.color.da_accent)
        val surface = ContextCompat.getColor(this, R.color.da_surface)
        val dark = ContextCompat.getColor(this, R.color.da_background)
        val text = ContextCompat.getColor(this, R.color.da_text)
        val border = ContextCompat.getColor(this, R.color.da_border)
        val buttonMinWidth = dp(if (labels.size >= 4) 110 else 130)

        val group = MaterialButtonToggleGroup(this).apply { isSingleSelection = true }
        val buttons = labels.map { label ->
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                this.text = label
                isAllCaps = false
                textSize = 21f
                minWidth = buttonMinWidth
                minimumHeight = dp(72)
                strokeColor = ColorStateList.valueOf(border)
            }.also {
                group.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(72)))
            }
        }
        fun paint(sel: Int) = buttons.forEachIndexed { i, b ->
            b.backgroundTintList = ColorStateList.valueOf(if (i == sel) accent else surface)
            b.setTextColor(if (i == sel) dark else text)
        }
        var current = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        paint(current)
        buttons.forEachIndexed { i, b ->
            b.setOnClickListener {
                if (i == current) return@setOnClickListener
                current = i
                paint(i)
                onChange(i)
            }
        }
        return group
    }

    private fun value(
        text: String,
        @ColorInt color: Int = ContextCompat.getColor(this, R.color.da_accent),
    ): View = TextView(this).apply {
        this.text = text
        textSize = 21f
        setTextColor(color)
        setPadding(dp(16), dp(20), dp(8), dp(20))
    }

    private fun button(text: String, danger: Boolean = false, onClick: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 20f
            minWidth = dp(200)
            minimumHeight = dp(72)
            cornerRadius = dp(22)
            setTextColor(
                if (danger) 0xFFFFFFFF.toInt()
                else ContextCompat.getColor(context, R.color.da_background),
            )
            backgroundTintList = ColorStateList.valueOf(
                if (danger) COLOR_DANGER else ContextCompat.getColor(context, R.color.da_accent),
            )
            setOnClickListener { onClick() }
        }

    private fun MaterialAlertDialogBuilder.showLarge(): AlertDialog =
        create().also { dialog ->
            showFullScreenDialog(dialog)
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.textSize = 32f
        }

    private fun showFullScreenDialog(dialog: Dialog) {
        val targetWindow = dialog.window
        targetWindow?.setFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        )
        @Suppress("DEPRECATION")
        targetWindow?.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        targetWindow?.let(::applyImmersiveFullscreen)
        dialog.show()
        targetWindow?.let {
            applyImmersiveFullscreen(it)
            it.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            it.decorView.requestLayout()
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen(targetWindow: Window) {
        targetWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val params = targetWindow.attributes
        params.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        targetWindow.attributes = params

        WindowCompat.setDecorFitsSystemWindows(targetWindow, false)
        val controller = WindowInsetsControllerCompat(targetWindow, targetWindow.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        targetWindow.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val SECTION_TAG = "section"
        private const val KEY_TAB = "tab"
        private const val BATTERY_RECHECK_MS = 3_000L
        private const val COLOR_DANGER = 0xFFB3404A.toInt()
        private const val COLOR_STATUS_OK = 0xFF4ADE80.toInt()
        private const val COLOR_STATUS_WARN = 0xFFFBBF24.toInt()

        const val EXTRA_TAB = "tab"
        const val TAB_CONNECTION = 0
        const val TAB_DISPLAY = 1
        const val TAB_CLUSTER = 2
        const val TAB_VEHICLE = 3
        const val TAB_ABOUT = 4

        /** Set when a reconnect-only setting changes during an active CarPlay session. */
        @Volatile
        var reconnectNeeded: Boolean = false

        /** Decoupled hook wired by the controller/service to react immediately to setting changes. */
        @Volatile
        var onSettingsApplied: ((SettingsChange) -> Unit)? = null

        private var lastTabId: Int = TAB_CONNECTION

        fun intent(context: Context, tab: Int? = null): Intent =
            Intent(context, Mg4PlaySettingsActivity::class.java).apply {
                tab?.let { putExtra(EXTRA_TAB, it) }
            }
    }
}
