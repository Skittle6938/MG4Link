package com.andrerinas.openheadunit.main

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.app.BaseActivity
import com.andrerinas.openheadunit.ota.OtaController
import com.andrerinas.openheadunit.ota.PicoVoice
import com.andrerinas.openheadunit.utils.AllgoPackage
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.CompatibilityReport
import com.andrerinas.openheadunit.utils.PhoneProfiles
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.SteeringKeyLog
import com.andrerinas.openheadunit.utils.SystemUI
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import java.io.File
import kotlin.math.roundToInt

/**
 * DiAuto for MG4 settings: five tabs on the left, each a short list of large cards. Every change is
 * saved at once; the ones read when Android Auto connects say so in their text.
 */
class DaSettingsActivity : BaseActivity() {

    private val settings get() = App.provide(this).settings
    private lateinit var tabBox: LinearLayout
    private lateinit var list: LinearLayout
    private var selectedTab = 0
    private var ota: OtaController? = null
    private var otaStatus: OtaController.Status? = null

    private enum class Tab(val label: Int, val icon: Int) {
        CONNECTION(R.string.dset_tab_connection, R.drawable.ic_wifi),
        DISPLAY(R.string.dset_tab_display, R.drawable.ic_da_display),
        SOUND(R.string.dset_tab_sound, R.drawable.ic_volume),
        CAR(R.string.dset_tab_car, R.drawable.ic_directions_car),
        MAPS(R.string.dset_section_maps, R.drawable.ic_map),
        NAVIGATION(R.string.dset_tab_navigation, R.drawable.ic_da_navigation),
        ABOUT(R.string.dset_tab_about, R.drawable.ic_da_about),
    }

    private var refreshOnReturn = false
    private val picoInstalled = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.data?.schemeSpecificPart == PicoVoice.PACKAGE && Tab.values()[selectedTab] == Tab.SOUND) {
                showTab(selectedTab)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.da_settings)
        tabBox = findViewById(R.id.settings_tabs)
        list = findViewById(R.id.settings_list)
        findViewById<View>(R.id.settings_back).setOnClickListener { finish() }
        // One switch for every page: the advanced options show under their own function when on.
        val advancedSwitch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_advanced_switch)
        // In the settings' own colours, as the selected choices: the theme's defaults drew it green.
        fun onOff(on: Int, off: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ContextCompat.getColor(this, on), ContextCompat.getColor(this, off)))
        advancedSwitch.thumbTintList = onOff(R.color.da_background, R.color.da_muted)
        advancedSwitch.trackTintList = onOff(R.color.da_accent, R.color.da_surface)
        advancedSwitch.trackDecorationTintList = onOff(R.color.da_accent, R.color.da_border)
        advancedSwitch.isChecked = settings.showAdvancedSettings
        advancedSwitch.setOnCheckedChangeListener { _, on ->
            settings.showAdvancedSettings = on
            showTab(selectedTab)
        }
        findViewById<View>(R.id.settings_advanced).setOnClickListener { advancedSwitch.toggle() }
        selectedTab = (savedInstanceState?.getInt(KEY_TAB) ?: intent.getIntExtra(EXTRA_TAB, lastTab))
            .coerceIn(0, Tab.values().lastIndex)
        ota = OtaController(this).also { controller ->
            controller.setStateListener { status ->
                otaStatus = status
                if (Tab.values()[selectedTab] == Tab.ABOUT) showTab(selectedTab)
            }
        }
        showTab(selectedTab)
        val picoFilter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
        ContextCompat.registerReceiver(this, picoInstalled, picoFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        SystemUI.applyWindow(window, Settings.FullscreenMode.IMMERSIVE)
        ota?.checkOnStartup()
        // Back from Aptoide: the Google voice row shows whether it is now installed.
        if (refreshOnReturn) {
            refreshOnReturn = false
            showTab(selectedTab)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) SystemUI.applyWindow(window, Settings.FullscreenMode.IMMERSIVE)
    }

    override fun onDestroy() {
        unregisterReceiver(picoInstalled)
        list.removeCallbacks(batteryRecheck)
        ota?.stop()
        ota = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, selectedTab)
    }

    private fun showTab(index: Int) {
        selectedTab = index
        lastTab = index
        buildTabs()
        list.removeAllViews()
        when (Tab.values()[index]) {
            Tab.CONNECTION -> connectionTab()
            Tab.DISPLAY -> displayTab()
            Tab.SOUND -> soundTab()
            Tab.CAR -> carTab()
            Tab.MAPS -> mapsTab()
            Tab.NAVIGATION -> navigationTab()
            Tab.ABOUT -> aboutTab()
        }
        dropEmptySections()
    }

    /** Takes back the section headers that ended up with no row under them. */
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

    private fun buildTabs() {
        tabBox.removeAllViews()
        val accent = ContextCompat.getColor(this, R.color.da_accent)
        val text = ContextCompat.getColor(this, R.color.da_text)
        Tab.values().forEachIndexed { i, tab ->
            val view = layoutInflater.inflate(R.layout.da_settings_tab, tabBox, false)
            val selected = i == selectedTab
            view.findViewById<ImageView>(R.id.tab_icon).apply {
                setImageResource(tab.icon)
                if (selected) imageTintList = ColorStateList.valueOf(accent)
            }
            view.findViewById<TextView>(R.id.tab_label).apply {
                setText(tab.label)
                if (selected) setTextColor(text)
            }
            if (selected) view.setBackgroundResource(R.drawable.da_tab_selected)
            view.setOnClickListener { if (i != selectedTab) showTab(i) }
            tabBox.addView(view)
        }
    }

    // --- Tabs ---------------------------------------------------------------------------------

    private fun connectionTab() {
        val advanced = settings.showAdvancedSettings
        // With settings for each phone (#90), the Connection section is the chosen phone's own.
        val phone = editedSettings()
        // Off for good on the firmwares known not to run it, and with an external Bluetooth module (#26).
        val wirelessPossible = FirmwareCompat.wirelessPossible(this)
        val wireless = wirelessPossible && phone.connectionModes.contains(Settings.ConnectionMode.WIFI)
        // The car's own wireless settings serve whichever phone goes wireless.
        val anyWireless = wirelessPossible &&
            (settings.connectionModes.contains(Settings.ConnectionMode.WIFI) || PhoneProfiles.anyWireless(this))
        if (settings.phoneProfiles) phonePicker(R.string.dset_settings_of_connection_summary)
        section(R.string.dset_section_connection)
        if (wirelessPossible) {
            row(R.string.dset_wireless, R.string.dset_wireless_summary, yesNo(wireless) { on ->
                val modes = phone.connectionModes.toMutableSet()
                if (on) modes.add(Settings.ConnectionMode.WIFI) else modes.remove(Settings.ConnectionMode.WIFI)
                modes.add(Settings.ConnectionMode.USB)
                phone.connectionModes = modes
                // Whether MG4Link starts with the car follows it (Settings.startsWithCar).
                Settings.syncAutoStartOnBootToDeviceStorage(this, Settings.startsWithCar(this))
                // The wireless-only rows come and go with it.
                showTab(selectedTab)
            })
        }
        if (wireless) {
            // One choice for both: No starts nothing until MG4Link is opened, In the background connects
            // without taking the screen, Yes connects and takes it. A USB session takes it too, unless
            // In the background: No is meant for wireless, a cable plugged in asks for Android Auto.
            val startLabels = listOf(R.string.dset_no, R.string.dset_open_background, R.string.dset_yes).map { getString(it) }
            val start = when {
                !phone.autoStartOnBoot -> 0
                phone.openProjectionOnConnect -> 2
                else -> 1
            }
            row(R.string.dset_start_with_car, R.string.dset_start_with_car_summary, choices(startLabels, start) {
                phone.autoStartOnBoot = it > 0
                phone.openProjectionOnConnect = it != 1
            })
        } else {
            // USB only: the phone connects once plugged in, whether it takes the screen is all there is to choose.
            row(R.string.dset_take_screen, R.string.dset_take_screen_summary, yesNo(phone.openProjectionOnConnect) {
                phone.openProjectionOnConnect = it
            })
        }
        val phoneHotspot = settings.phoneHotspotMode
        section(R.string.dset_section_phones)
        // Which paired phone goes wireless when several are there: nothing to choose with USB only.
        if (anyWireless) row(R.string.dset_phones, R.string.dset_phones_summary, value(phonesLabel()) { pickPhone() })
        // MG4Link calls the phone over Bluetooth to start a wireless session (AapService's
        // reconnect watchdog skips it without wireless), and waits for the car's Bluetooth links in
        // the wireless handshake only (NativeAaHandshakeManager).
        if (anyWireless && advanced) {
            val firstCalls = listOf(0, 5, 15, 30)
            row(R.string.dset_first_call_delay, R.string.dset_first_call_delay_summary,
                choices(firstCalls.map { "$it s" }, firstCalls.indexOf(settings.firstPhoneCallDelaySeconds).takeIf { it >= 0 } ?: 2) {
                    settings.firstPhoneCallDelaySeconds = firstCalls[it]
                })
            row(R.string.dset_wait_bt_links, R.string.dset_wait_bt_links_summary,
                yesNo(settings.waitForBluetoothLinks) { settings.waitForBluetoothLinks = it })
        }
        // Two drivers, two phones: each keeps its own settings (#90).
        row(R.string.dset_phone_profiles, R.string.dset_phone_profiles_summary, yesNo(settings.phoneProfiles) {
            settings.phoneProfiles = it
            editedPhone = null
            showTab(selectedTab)
        })
        section(R.string.dset_section_car_wifi)
        // Internet for the car over its Wi-Fi client while a USB session runs (UsbWifiClient).
        row(R.string.dset_usb_wifi, R.string.dset_usb_wifi_summary, yesNo(settings.usbWifiClient) {
            settings.usbWifiClient = it
        })
        if (advanced || !wirelessPossible || phoneHotspot) {
            row(R.string.dset_phone_hotspot, R.string.dset_phone_hotspot_summary, phoneHotspotControl(phoneHotspot))
        }
        // The car's Wi-Fi client and access point settings for car-hotspot wireless sessions.
        if (anyWireless && advanced) {
            // Experimental: turning it on first explains what it does in each case and what it costs.
            row(R.string.dset_keep_car_wifi, R.string.dset_keep_car_wifi_summary, yesNo(settings.keepCarWifi) { on ->
                if (!on) {
                    settings.keepCarWifi = false
                    return@yesNo
                }
                keepCarWifiDialog().setOnDismissListener { showTab(selectedTab) }
            })
            val delays = listOf(10, 30, 60, 120, 300)
            val delay = delays.indexOf(settings.stationRestoreDelaySeconds).takeIf { it >= 0 } ?: 2
            row(R.string.dset_station_delay, R.string.dset_station_delay_summary,
                choices(listOf("10 s", "30 s", "1 min", "2 min", "5 min"), delay) {
                    settings.stationRestoreDelaySeconds = delays[it]
                })
            wifiChannelRow()
        }
        // A wireless adapter (dongle) plugs into USB: its option stays with USB only. Experimental.
        if (advanced) {
            section(R.string.dset_section_dongle)
            row(R.string.dset_dongle_bt_guard, R.string.dset_dongle_bt_guard_summary,
                yesNo(settings.dongleBluetoothGuard) {
                    settings.dongleBluetoothGuard = it
                    com.andrerinas.openheadunit.utils.DongleBluetoothGuard.onSettingChanged(this, it)
                    showTab(selectedTab)
                })
            // An option's own settings show only while it is on.
            if (settings.dongleBluetoothGuard) {
                val dongleWaits = listOf(60, 120, 180, 300)
                row(R.string.dset_dongle_wait, R.string.dset_dongle_wait_summary,
                    choices(listOf("1 min", "2 min", "3 min", "5 min"),
                        dongleWaits.indexOf(settings.dongleWaitSeconds).takeIf { it >= 0 } ?: 2) {
                        settings.dongleWaitSeconds = dongleWaits[it]
                    })
            }
        }
    }

    /** Toggle for phone hotspot mode paired with a circular "i" setup-guide button. */
    private fun phoneHotspotControl(enabled: Boolean): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val infoBtn = TextView(this).apply {
            text = "i"
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.da_text))
            contentDescription = getString(R.string.dset_phone_hotspot_info_cd)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.da_surface))
                setStroke(dp(1), ContextCompat.getColor(context, R.color.da_border))
            }
            val ripple = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
                foreground = ContextCompat.getDrawable(context, ripple.resourceId)
            }
            setOnClickListener { phoneHotspotInfoDialog() }
        }
        box.addView(infoBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            marginEnd = dp(12)
        })
        box.addView(yesNo(enabled) { on ->
            settings.phoneHotspotMode = on
            Settings.syncAutoStartOnBootToDeviceStorage(this, Settings.startsWithCar(this))
            showTab(selectedTab)
        })
        return box
    }

    private fun phoneHotspotInfoDialog() {
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_phone_hotspot_info_title)
            .setMessage(R.string.dset_phone_hotspot_info_body)
            .setPositiveButton(android.R.string.ok, null)
            .showImmersive()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    /** In Auto, the channel in use is shown greyed after the row's title. */
    private fun wifiChannelRow() {
        val channels = listOf(0) + com.andrerinas.openheadunit.utils.WifiChannelPicker.CHANNELS
        val title = getString(R.string.dset_wifi_channel)
        val titleText: CharSequence = if (settings.wifiChannel == 0) {
            val current = com.andrerinas.openheadunit.utils.WifiChannelPicker.configuredChannel(this).toString()
            android.text.SpannableString("$title  $current").apply {
                setSpan(android.text.style.ForegroundColorSpan(ContextCompat.getColor(this@DaSettingsActivity, R.color.da_muted)),
                    title.length, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else title
        rowText(titleText, getString(R.string.dset_wifi_channel_summary),
            choices(listOf(getString(R.string.dset_wifi_channel_auto)) + channels.drop(1).map { it.toString() }, channels.indexOf(settings.wifiChannel)) {
                settings.wifiChannel = channels[it]
                // Applied now when no phone is on the access point, else at its next start.
                if (!App.provide(this).commManager.isConnected) {
                    val app = applicationContext
                    Thread { com.andrerinas.openheadunit.utils.HotspotManager.restart(app) }.start()
                }
                showTab(selectedTab)
            })
    }

    private fun displayTab() {
        val advanced = settings.showAdvancedSettings
        // With settings for each phone (#90), this whole page is the chosen phone's own: the live
        // settings for the phone connected now, its profile for another.
        val phone = if (editingLivePhone()) settings else editedSettings()
        if (settings.phoneProfiles) phonePicker(R.string.dset_settings_of_display_summary)
        val clusterPicture = clusterCanShowPicture()
        section(R.string.dset_section_android_auto)
        val sizes = listOf(DPI_SMALL, DPI_AUTO, DPI_LARGE)
        val size = sizes.indexOf(phone.dpiPixelDensity).takeIf { it >= 0 } ?: 1
        row(R.string.dset_ui_size, R.string.dset_ui_size_summary,
            choices(listOf(getString(R.string.dset_small), getString(R.string.dset_normal), getString(R.string.dset_large)), size) {
                phone.dpiPixelDensity = sizes[it]
                phoneAppliesOnReconnect()
            })
        val modes = listOf(Settings.NightMode.AUTO, Settings.NightMode.SUN, Settings.NightMode.DAY, Settings.NightMode.NIGHT)
        val mode = modes.indexOf(phone.nightMode).takeIf { it >= 0 } ?: 0
        row(R.string.dset_night, R.string.dset_night_summary_modes,
            choices(listOf(R.string.dset_night_car, R.string.dset_night_sun, R.string.dset_day, R.string.dset_night_only).map { getString(it) }, mode) {
                phone.nightMode = modes[it]
                sendBroadcast(Intent(com.andrerinas.openheadunit.aap.AapService.ACTION_REQUEST_NIGHT_MODE_UPDATE).setPackage(packageName))
            })
        // Full screen: the same setting the two-finger swipe changes, exposed in the UI. Default is
        // IMMERSIVE (the whole screen); NAV_ONLY keeps the car's top strip above Android Auto.
        val fullscreenModes = listOf(Settings.FullscreenMode.IMMERSIVE, Settings.FullscreenMode.NAV_ONLY)
        val fullscreen = fullscreenModes.indexOf(phone.fullscreenMode).takeIf { it >= 0 } ?: 0
        row(R.string.dset_fullscreen, R.string.dset_fullscreen_summary,
            choices(listOf(getString(R.string.dset_fullscreen_whole), getString(R.string.dset_fullscreen_car_bar)), fullscreen) {
                phone.fullscreenMode = fullscreenModes[it]
                phoneAppliesOnReconnect()
            })
        if (advanced) {
            // The SWI68 call banner note only where it applies.
            val swi68 = runCatching { com.evsuite.hardware.FirmwareInfo.getGeneration() }.getOrNull() ==
                com.evsuite.hardware.FirmwareInfo.Gen.SWI68
            rowText(getString(R.string.dset_car_pulldown), getString(R.string.dset_car_pulldown_summary) +
                if (swi68) " " + getString(R.string.dset_car_pulldown_swi68) else "",
                yesNo(phone.carPullDownOverAndroidAuto) { phone.carPullDownOverAndroidAuto = it })
            val compatibilityResolution = Settings.Resolution._1280x720.id
            row(R.string.dset_video_res, R.string.dset_video_res_summary,
                choices(listOf(getString(R.string.dset_auto), "720p"),
                    if (phone.resolutionId == compatibilityResolution) 1 else 0) {
                    phone.resolutionId = if (it == 1) compatibilityResolution else Settings.Resolution._1920x1080.id
                    phoneAppliesOnReconnect()
                })
            row(R.string.dset_video_fps, R.string.dset_video_fps_summary,
                choices(listOf("30 fps", "60 fps"),
                    if (phone.fpsLimit == 60) 1 else 0) {
                    phone.fpsLimit = if (it == 1) 60 else 30
                    phoneAppliesOnReconnect()
                })
        }
        // The Standard's cluster (SWI69) has no picture link, so no media page to draw on.
        if (clusterPicture || phone.clusterMedia) {
            section(R.string.dset_section_cluster)
            row(R.string.dset_cluster_media, R.string.dset_cluster_media_summary, yesNo(phone.clusterMedia) {
                phone.clusterMedia = it
            })
        }
    }

    /** The phone whose own settings Connection and Display show (#90), as its profile id. */
    private var editedPhone: String? = null

    private fun editedId(): String {
        val id = editedPhone?.takeIf { it == PhoneProfiles.OTHERS || it in PhoneProfiles.phones(this) }
            ?: PhoneProfiles.shownFirst(this)
        editedPhone = id
        return id
    }

    /** The settings Connection and Display change: with settings for each phone, the chosen phone's own (#90). */
    private fun editedSettings(): Settings =
        if (settings.phoneProfiles) PhoneProfiles.settingsOf(this, editedId()) else settings

    /** Whether the settings changed are those Android Auto runs with now. */
    private fun editingLivePhone(): Boolean = !settings.phoneProfiles || editedId() == PhoneProfiles.activeId

    /** At the top of Connection and Display (#90): whose settings the page shows, and the choice of another. */
    private fun phonePicker(summary: Int) {
        val id = editedId()
        val text = getString(summary) +
            if (id == PhoneProfiles.OTHERS) " " + getString(R.string.dset_other_phones_summary) else ""
        rowText(getString(R.string.dset_settings_of), text, value(phoneLabel(id)) { pickEditedPhone() })
    }

    private fun phoneLabel(id: String): String {
        val name = if (id == PhoneProfiles.OTHERS) getString(R.string.dset_other_phones)
            else PhoneProfiles.name(this, id) ?: getString(R.string.dset_phone_unnamed)
        return if (id == PhoneProfiles.activeId) getString(R.string.dset_phone_connected, name) else name
    }

    /** The phones with settings of their own, then the other phones. */
    private fun pickEditedPhone() {
        val ids = PhoneProfiles.phones(this) + PhoneProfiles.OTHERS
        pickOne(R.string.dset_settings_of, ids.map { phoneLabel(it) }, ids.indexOf(editedId())) {
            editedPhone = ids[it]
            showTab(selectedTab)
        }
    }

    /** A list to pick one item from, its rows as large as the settings' own for the car's screen. */
    private fun pickOne(
        title: Int,
        labels: List<String>,
        selected: Int,
        columns: Int = 1,
        onPick: (Int) -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null
        fun makeRadio(i: Int, label: String): android.widget.RadioButton =
            android.widget.RadioButton(this).apply {
                text = label
                textSize = 22f
                minimumHeight = dp(72)
                isChecked = i == selected
                setTextColor(ContextCompat.getColor(context, R.color.da_text))
                buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.da_accent))
                setOnClickListener {
                    dialog?.dismiss()
                    onPick(i)
                }
            }
        if (columns > 1) {
            val rows = (labels.size + columns - 1) / columns
            for (r in 0 until rows) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until columns) {
                    val i = r * columns + c
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    if (i < labels.size) {
                        row.addView(makeRadio(i, labels[i]), lp)
                    } else {
                        row.addView(android.view.View(this), lp)
                    }
                }
                box.addView(row)
            }
        } else {
            labels.forEachIndexed { i, label ->
                box.addView(makeRadio(i, label))
            }
        }
        dialog = MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(title)
            .setView(android.widget.ScrollView(this).apply {
                isScrollbarFadingEnabled = false
                addView(box)
            })
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    /**
     * Whether the instrument cluster can show a picture from the head unit. Not on the MG4 Standard
     * (SWI69): its bootloader leaves the cluster's video link off and the kernel has no driver for it.
     */
    private fun clusterCanShowPicture(): Boolean =
        runCatching { !com.evsuite.hardware.FirmwareInfo.clusterVideoOff() }.getOrDefault(true)

    /** A small heading over the rows that follow it. */
    private fun section(title: Int) {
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

    /** The extra map's density, in a list: 120 and 160 dpi are marked as Android's standard ones. */
    private fun pickMapDensity(phone: Settings, cluster: Boolean) {
        val densities = com.andrerinas.openheadunit.aap.ClusterSinkProbe.MAP_DENSITIES
        val labels = densities.map {
            if (it == 120 || it == 160) getString(R.string.dset_dpi_standard, it) else getString(R.string.dset_dpi, it)
        }
        pickOne(R.string.dset_cluster_map_size, labels, densities.indexOf(phone.extraMapDpi), columns = 2) { which ->
            if (cluster) phone.clusterMapDpi = densities[which] else phone.tileMapDpi = densities[which]
            phoneAppliesOnReconnect()
            showTab(selectedTab)
        }
    }

    private fun soundTab() {
        val advanced = settings.showAdvancedSettings
        // With the music over Bluetooth the voice always has its own channel (AapAudio, AapControl).
        val separate = settings.separateAudioStreams || settings.musicViaBluetooth
        section(R.string.dset_section_audio)
        row(R.string.dset_bt_music, R.string.dset_bt_music_summary, yesNo(settings.musicViaBluetooth) {
            settings.musicViaBluetooth = it
            appliesOnReconnect()
            showTab(selectedTab)
        })
        if (!settings.musicViaBluetooth) {
            row(R.string.dset_separate, R.string.dset_separate_summary, yesNo(settings.separateAudioStreams) {
                settings.separateAudioStreams = it
                appliesOnReconnect()
                showTab(selectedTab)
            })
        }
        section(R.string.dset_section_voice)
        // Only mixed with the music can the voice be boosted (see AapAudio).
        if (!separate) {
            row(R.string.dset_voice_volume, R.string.dset_voice_volume_summary, level(settings.assistantVolumeOffset) {
                settings.assistantVolumeOffset = it
                settings.navigationVolumeOffset = it
                // The level is read when the voice channels open, at connection.
                appliesOnReconnect()
            })
        }
        // The voice at the rate the car's own Android Auto asks the phone for (#85).
        val voiceRate = com.andrerinas.openheadunit.aap.GuidanceRate
        val refused = settings.guidanceHighQuality && settings.guidanceRefusals >= voiceRate.LIMIT
        if (advanced) {
            row(R.string.dset_voice_hq, if (refused) R.string.dset_voice_hq_refused else R.string.dset_voice_hq_summary,
                yesNo(settings.guidanceHighQuality) {
                    settings.guidanceHighQuality = it
                    appliesOnReconnect()
                    showTab(selectedTab)
                })
        }
        // Asked at 16 kHz, the voice can be cleaned up on its own channel (from the next prompt on).
        val standardVoice = voiceRate.declared(settings.guidanceHighQuality, settings.guidanceRefusals) == voiceRate.STANDARD
        if (advanced && standardVoice && separate) {
            note(R.string.dset_voice_experimental)
            row(R.string.dset_voice_enhance, R.string.dset_voice_enhance_summary,
                choices(listOf(R.string.dset_voice_enhance_standard, R.string.dset_voice_enhance_light,
                    R.string.dset_voice_enhance_strong, R.string.dset_voice_enhance_neural).map { getString(it) }, settings.voiceEnhancement) {
                    settings.voiceEnhancement = it
                })
            row(R.string.dset_voice_clarity, R.string.dset_voice_clarity_summary, yesNo(settings.voiceClarity) {
                settings.voiceClarity = it
            })
            val pads = listOf(0, 3, 6)
            row(R.string.dset_voice_headroom, R.string.dset_voice_headroom_summary,
                choices(listOf("0 dB", "-3 dB", "-6 dB"), pads.indexOf(settings.voiceHeadroomDb).coerceAtLeast(0)) {
                    settings.voiceHeadroomDb = pads[it]
                })
        }
        // With the music over Bluetooth, Android Auto sends no music: its format and buffer do nothing.
        if (advanced && !settings.musicViaBluetooth) {
            section(R.string.dset_section_music)
            row(R.string.dset_music_pcm, R.string.dset_music_pcm_summary, yesNo(!settings.useAacAudio) {
                settings.useAacAudio = !it
                appliesOnReconnect()
            })
            val buffers = listOf(0, 200, 500, 1000, 1500)
            val buffer = buffers.indexOf(settings.mediaAudioBufferMillis).takeIf { it >= 0 } ?: 3
            row(R.string.dset_buffer, R.string.dset_buffer_summary,
                choices(listOf(getString(R.string.dset_buffer_min), "0,2 s", "0,5 s", "1 s", "1,5 s"), buffer) {
                    settings.mediaAudioBufferMillis = buffers[it]
                    appliesOnReconnect()
                })
        }
        // The voice that says other apps' commands to the phone's assistant (#71, #100): only for
        // the few apps that drive the assistant, so last, with the advanced options.
        if (advanced) appVoiceSection()
    }

    private fun appVoiceSection() {
        section(R.string.dset_section_app_voice)
        note(R.string.dset_app_voice_note)
        val engine = when {
            !settings.appVoiceCommands -> 0
            settings.assistantUsePico -> 2
            else -> 1
        }
        row(R.string.dset_assistant_voice, R.string.dset_assistant_voice_summary,
            choices(listOf(getString(R.string.dset_app_voice_off), getString(R.string.dset_google_voice_recommended),
                getString(R.string.dset_pico_voice)), engine) {
                settings.appVoiceCommands = it != 0
                if (it != 0) settings.assistantUsePico = it == 2
                showTab(selectedTab)
            })
        if (!settings.appVoiceCommands) return
        val googleVoice = com.andrerinas.openheadunit.utils.GoogleVoice
        row(R.string.dset_google_voice, R.string.dset_google_voice_options,
            if (googleVoice.isInstalled(this)) value(getString(R.string.dset_google_voice_installed), null)
            else button(getString(R.string.dset_google_voice_install)) {
                refreshOnReturn = true
                googleVoice.openStore(this) {
                    Toast.makeText(this, R.string.dset_google_voice_no_store, Toast.LENGTH_LONG).show()
                }
            })
        row(R.string.dset_pico_voice, R.string.dset_pico_voice_summary,
            if (PicoVoice.isInstalled(this)) value(getString(R.string.dset_google_voice_installed), null)
            else button(getString(R.string.dset_google_voice_install)) { PicoVoice.install(this) })
    }

    private fun carTab() {
        val advanced = settings.showAdvancedSettings
        // Each choice is saved at once; the reset button puts everything back on automatic.
        val battery = com.andrerinas.openheadunit.vehicle.BatteryCapacityResolver.current(this)
        // One choice for all: the version gives Maps its capacity, charging curve and consumption model.
        com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.snapshot()?.let { snap ->
            rowText(getString(R.string.battery_live_from_car), "", value(
                "${snap.batteryPercent.roundToInt()} % " +
                    // MG4Dash's True SOC: the share of the energy left, then the car's own %.
                    (if (snap.scale != null) getString(R.string.battery_live_car_percent, snap.carPercent.roundToInt()) + " " else "") +
                    "· " + getString(R.string.battery_value_km, snap.rangeKm) + " · " +
                    getString(R.string.battery_live_energy_value, snap.currentWh / 1000.0, snap.capacityWh / 1000.0) +
                    // What the second figure is: the battery less its wear, not another battery (#94).
                    (battery.pack?.let { " · " + getString(R.string.battery_live_health, it, battery.sohPercent) } ?: ""),
                null,
            ))
        }
        section(R.string.dset_section_abrp)
        // ABRP live data over the car's T-box: off by default, the token is the user's.
        // Turning it on asks for the token first, with a test; cancelling leaves it off.
        row(R.string.dset_abrp, R.string.dset_abrp_summary, yesNo(settings.abrpEnabled) { on ->
            if (on) {
                abrpTokenDialog(enabling = true)
            } else {
                settings.abrpEnabled = false
                showTab(selectedTab)
            }
        })
        if (settings.abrpEnabled) {
            rowText(getString(R.string.dset_abrp_token), getString(R.string.dset_abrp_token_summary),
                value(masked(settings.abrpToken)) { abrpTokenDialog(enabling = false) })
            rowText(getString(R.string.dset_abrp_key), getString(R.string.dset_abrp_key_summary),
                value(masked(settings.abrpApiKey)) {
                    editText(R.string.dset_abrp_key, settings.abrpApiKey) { settings.abrpApiKey = it }
                })
        }
        // Battery heating where the firmware has it; the battery's figures feed Maps' range and ABRP
        // (Mg4EnergyProvider, AbrpUploader), so they show while one of them is on.
        val figuresUsed = settings.batteryForGoogleMaps || settings.abrpEnabled
        if (advanced && figuresUsed) section(R.string.dset_section_battery)
        if (advanced && figuresUsed) {
            // Until the car gives its battery, the default 64 kWh pack would show wrong figures.
            val waiting = batteryWaiting(battery)
            list.removeCallbacks(batteryRecheck)
            if (waiting) list.postDelayed(batteryRecheck, BATTERY_RECHECK_MS)
            val waitText = getString(R.string.dset_battery_waiting)
            rowText(getString(R.string.dset_variant), getString(R.string.dset_variant_summary),
                value(if (waiting) waitText else variantLabel(battery)) { pickVariant() })
            rowText(getString(R.string.battery_net_capacity_kwh), getString(R.string.battery_net_capacity_enter),
                value(if (waiting) waitText else batteryCapacityText(this, battery)) { editCapacity(battery.netKwh) })
            rowText(getString(R.string.battery_soh_percent), getString(R.string.dset_soh_summary),
                value(if (waiting) waitText else batterySohText(this, battery)) { editSoh(battery.sohPercent) })
            row(R.string.dset_battery_reset, R.string.dset_battery_reset_summary,
                button(getString(R.string.dset_battery_reset_button)) { resetBattery() })
        }
    }

    /** Google Maps EV settings only: range, charging margins, trip recording, preheat, and Maps learning. */
    private fun mapsTab() {
        val advanced = settings.showAdvancedSettings
        // The charging margins are the chosen phone's own settings (#90).
        val phone = if (editingLivePhone()) settings else editedSettings()
        if (settings.phoneProfiles) phonePicker(R.string.dset_settings_of_maps_summary)
        section(R.string.dset_section_maps_battery)
        row(R.string.dset_maps_range, R.string.dset_maps_range_summary, yesNo(settings.batteryForGoogleMaps) {
            settings.batteryForGoogleMaps = it
            // The trips only serve the range Maps is sent.
            showTab(selectedTab)
        })
        // Maps always gets MG4Link's consumption model with the range (Mg4EnergyReporter): no option.
        if (settings.batteryForGoogleMaps) {
            // Maps plans its charging stops to arrive with at least this much (sensor 26), and aims
            // for the destination figure when it plans a new route. Typed by hand; empty = Google's.
            row(R.string.dset_min_charger_arrival, R.string.dset_min_charger_arrival_summary,
                value(percentOrAuto(phone.evMinChargerArrivalPercent)) {
                    editPercent(R.string.dset_min_charger_arrival, phone.evMinChargerArrivalPercent,
                        com.andrerinas.openheadunit.utils.Settings.EV_MIN_CHARGER_RANGE) { phone.evMinChargerArrivalPercent = it }
                })
            row(R.string.dset_destination_arrival, R.string.dset_destination_arrival_summary,
                value(percentOrAuto(phone.evDestinationArrivalPercent)) {
                    editPercent(R.string.dset_destination_arrival, phone.evDestinationArrivalPercent,
                        com.andrerinas.openheadunit.utils.Settings.EV_DESTINATION_RANGE) { phone.evDestinationArrivalPercent = it }
                })
            row(R.string.trip_option, R.string.trip_option_summary, yesNo(settings.tripRecording) {
                settings.tripRecording = it
                // The drive under way is kept if it can already check Maps' forecast.
                if (!it) com.andrerinas.openheadunit.vehicle.TripRecorder.finish(this, "option_off")
                showTab(selectedTab)
            })
            if (settings.tripRecording) {
                val saved = com.andrerinas.openheadunit.vehicle.TripRecorder.savedCount(this)
                rowText(getString(R.string.trip_files), getString(R.string.trip_files_summary, saved),
                    button(getString(R.string.trip_copy)) { copyTripsToUsb() })
            }
        }
        // Battery heating before a charging stop of Maps' route, where the firmware has it.
        val heating = com.andrerinas.openheadunit.vehicle.ChargeStopPreheatPolicy.supportedOnThisCar()
        if (heating) {
            row(R.string.dset_preheat, R.string.dset_preheat_summary, yesNo(settings.batteryPreheatBeforeCharger) {
                settings.batteryPreheatBeforeCharger = it
                showTab(selectedTab)
            })
            if (settings.batteryPreheatBeforeCharger) {
                row(R.string.dset_preheat_lead, R.string.dset_preheat_lead_summary,
                    value(getString(R.string.dset_minutes, settings.batteryPreheatMinutes)) { pickPreheatLead() })
            }
        }
        if (advanced && settings.batteryForGoogleMaps) mapsLearningSection()
    }

    /** Navigation displays and other-app consumption learning (extra map, cluster, OwnLearning). */
    private fun navigationTab() {
        val advanced = settings.showAdvancedSettings
        // The extra map and cluster settings are the chosen phone's own (#90).
        val phone = if (editingLivePhone()) settings else editedSettings()
        val clusterPicture = clusterCanShowPicture()
        // The extra map (#77) and, when on, where it shows and how. It shows on the cluster (not the
        // Standard's, SWI69) or in the tile another app lends (ProjectionTileService), MG4 Dash's or any
        // other's; with neither, nothing to set.
        val tile = cachedTileLenderInstalled
        if (settings.phoneProfiles && (clusterPicture || tile)) {
            phonePicker(R.string.dset_settings_of_navigation_summary)
        }
        val cluster = phone.mapTarget == Settings.MAP_TARGET_CLUSTER
        val targetPossible = if (cluster) clusterPicture else tile
        if (clusterPicture || tile) {
            section(R.string.dset_section_extra_map)
            row(R.string.dset_extra_map, R.string.dset_extra_map_summary, yesNo(phone.extraMap) {
                phone.extraMap = it
                // The cluster shows the map or the advanced guidance, never both.
                if (it && phone.mapTarget == Settings.MAP_TARGET_CLUSTER) phone.clusterAdvancedGuidance = false
                phoneAppliesOnReconnect()
                showTab(selectedTab)
            })
        }
        if (phone.extraMap && (clusterPicture || tile)) {
            // A choice only when both places can show it, or to leave one that cannot.
            if (clusterPicture && tile || !targetPossible) {
                row(R.string.dset_map_target, R.string.dset_map_target_summary,
                    choices(listOf(getString(R.string.dset_map_target_cluster), getString(R.string.dset_map_target_dash)),
                        phone.mapTarget) {
                        phone.mapTarget = it
                        if (it == Settings.MAP_TARGET_CLUSTER) phone.clusterAdvancedGuidance = false
                        phoneAppliesOnReconnect()
                        showTab(selectedTab)
                    })
            }
            // On the cluster the map is always dark (ClusterSinkProbe.mapTheme): the theme is the tile's.
            // Auto by default, which follows MG4Link's own day/night; forcing it is an advanced option.
            if (!cluster && advanced) {
                row(R.string.dset_map_theme, R.string.dset_map_theme_summary,
                    choices(listOf(R.string.dset_map_theme_auto, R.string.dset_map_theme_light, R.string.dset_map_theme_dark)
                        .map { getString(it) }, phone.mapTheme) {
                        phone.mapTheme = it
                        phoneAppliesOnReconnect()
                    })
            }
            // MG4Link's own estimate, said so in its summary: Maps does not send its figure (#86). It reads
            // the car's battery from Mg4EnergyProvider, which only runs with the range sent to Maps.
            if (settings.batteryForGoogleMaps) {
                row(R.string.dset_cluster_arrival, R.string.dset_cluster_arrival_summary, yesNo(phone.clusterArrivalBattery) {
                    phone.clusterArrivalBattery = it
                })
            }
            if (advanced) {
                // The size Maps draws its panels at, on the cluster or in an app's tile, kept for each (#86).
                rowText(getString(R.string.dset_cluster_map_size), getString(R.string.dset_cluster_map_size_summary),
                    value(getString(R.string.dset_dpi, phone.extraMapDpi)) { pickMapDensity(phone, cluster) })
            }
        }
        // The advanced guidance in place of the car's arrows, where the cluster can show a picture.
        if (clusterPicture) {
            row(R.string.dset_cluster_guidance, R.string.dset_cluster_guidance_summary, yesNo(phone.clusterAdvancedGuidance) {
                phone.clusterAdvancedGuidance = it
                if (it && phone.extraMap && phone.mapTarget == Settings.MAP_TARGET_CLUSTER) {
                    phone.mapTarget = Settings.MAP_TARGET_DASH
                    phoneAppliesOnReconnect()
                }
                showTab(selectedTab)
            })
        }
        // Faded or sharp edges for what MG4Link draws on the cluster (#108).
        if (advanced && clusterPicture && ((phone.extraMap && cluster) || phone.clusterAdvancedGuidance)) {
            row(R.string.dset_cluster_edge_fade, R.string.dset_cluster_edge_fade_summary, yesNo(phone.clusterEdgeFade) {
                phone.clusterEdgeFade = it
                phoneAppliesOnReconnect()
            })
        }
        if (advanced && settings.batteryForGoogleMaps) otherAppsLearningSection()
        if (list.childCount == 0) note(R.string.dset_navigation_empty)
    }

    /** Consumption learning for Google Maps (vehicle/ConsumptionLearning) (#114). */
    private fun mapsLearningSection() {
        val learning = com.andrerinas.openheadunit.vehicle.ConsumptionLearning
        section(R.string.learn_section_maps)
        row(R.string.learn_option, R.string.learn_option_summary, yesNo(settings.consumptionLearning) {
            settings.consumptionLearning = it
            learning.onSettingsChanged(this)
            learningOptionOff(it)
            com.andrerinas.openheadunit.vehicle.Mg4EnergyReporter.resend()
            showTab(selectedTab)
        })
        if (settings.consumptionLearning) {
            rowText(getString(R.string.learn_state), learningLine(learning), button(getString(R.string.learn_details)) { showMapsLearning() })
            row(R.string.learn_margin, R.string.learn_margin_summary,
                value(getString(R.string.learn_percent, settings.consumptionMarginPercent)) { pickLearningMargin(other = false) })
        }
    }

    /** Consumption learning for other navigation apps such as Waze or ABRP (vehicle/OwnLearning) (#114). */
    private fun otherAppsLearningSection() {
        val own = com.andrerinas.openheadunit.vehicle.OwnLearning
        section(R.string.learn_section_other)
        row(R.string.learn_other_option, R.string.learn_other_option_summary, yesNo(settings.otherAppsLearning) {
            settings.otherAppsLearning = it
            own.onSettingsChanged(this)
            learningOptionOff(it)
            showTab(selectedTab)
        })
        if (settings.otherAppsLearning) {
            rowText(getString(R.string.learn_state), learningLine(own), button(getString(R.string.learn_details)) { showOtherLearning() })
            row(R.string.learn_margin, R.string.learn_other_margin_summary,
                value(getString(R.string.learn_percent, settings.otherAppsMarginPercent)) { pickLearningMargin(other = true) })
        }
    }

    /** Where a learning stands, in one line: its state, its trips and kilometres, its mean gap at arrival. */
    private fun learningLine(learning: com.andrerinas.openheadunit.vehicle.GuidedLearning): String {
        val state = learning.snapshot(this)
        val status = learningStatus(state)
        if (state.learned == 0) return getString(R.string.learn_line_none, status)
        val line = resources.getQuantityString(R.plurals.learn_line, state.learned, status, state.learned, kilometres(state.km))
        val gap = learning.accuracy(learning.entries(this))?.first ?: return line
        return getString(R.string.learn_line_gap, line, signedPercent(gap))
    }

    /** A learning was turned off: with nothing else recording, the trip under way goes. */
    private fun learningOptionOff(on: Boolean) {
        if (!on && !settings.tripRecording && !settings.consumptionLearning && !settings.otherAppsLearning) {
            com.andrerinas.openheadunit.vehicle.TripRecorder.finish(this, "option_off", keep = false)
        }
    }

    private fun learningStatus(state: com.andrerinas.openheadunit.vehicle.ConsumptionLearner.State): String = when {
        state.check -> getString(R.string.learn_state_check)
        state.frozen -> getString(R.string.learn_state_frozen)
        state.observing -> getString(R.string.learn_state_observing, state.learned, com.andrerinas.openheadunit.vehicle.ConsumptionLearner.WARMUP)
        else -> getString(R.string.learn_state_active)
    }

    private fun kilometres(km: Double): String = String.format(java.util.Locale.getDefault(), "%,d", Math.round(km))

    /** The rows [build] adds, put in [into] instead of the settings' list. */
    private fun rowsInto(into: LinearLayout, build: () -> Unit) {
        val outer = list
        list = into
        try {
            build()
        } finally {
            list = outer
        }
    }

    /**
     * A learning's figures in a popup as wide as the car's screen allows: the rows [left] and
     * [right] add in two columns, then the [actions] it makes (given a way to close the popup) and
     * Close.
     */
    private fun learningPopup(title: Int, left: () -> Unit, right: () -> Unit, actions: (close: () -> Unit) -> List<View>) {
        var dialog: androidx.appcompat.app.AlertDialog? = null
        fun column(build: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            rowsInto(this, build)
        }
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(column(left), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(android.widget.Space(context), LinearLayout.LayoutParams(dp(14), 1))
            addView(column(right), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        // The title and the actions share the top line: the figures get the rest of the screen, whole.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = getString(title)
                textSize = 30f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(context, R.color.da_text))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            actions { dialog?.dismiss() }.forEach { v ->
                addView(android.widget.Space(context), LinearLayout.LayoutParams(dp(14), 1))
                addView(v)
            }
            addView(android.widget.Space(context), LinearLayout.LayoutParams(dp(8), 1))
            addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.learn_close)
                isAllCaps = false
                textSize = 24f
                minimumHeight = dp(72)
                setTextColor(ContextCompat.getColor(context, R.color.da_accent))
                setOnClickListener { dialog?.dismiss() }
            })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            addView(columns)
        }
        // Nearly the whole screen: the dialog's own wide margins (80 dp above and below) left out.
        dialog = MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setBackgroundInsetTop(dp(8)).setBackgroundInsetBottom(dp(8))
            .setBackgroundInsetStart(dp(8)).setBackgroundInsetEnd(dp(8))
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .showLarge()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * POPUP_WIDTH).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        lastPopup = dialog
    }

    /** The popup shown last, for the screenshots' test. */
    internal var lastPopup: androidx.appcompat.app.AlertDialog? = null

    /** Cells of [build]'s rows, two by two, each half as wide as its column. */
    private fun pairs(rows: List<() -> Unit>) {
        rows.chunked(2).forEach { pair ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, build ->
                rowsInto(line, build)
                line.getChildAt(line.childCount - 1).layoutParams =
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        bottomMargin = dp(14)
                        if (i > 0) marginStart = dp(14)
                    }
            }
            if (pair.size == 1) line.addView(android.widget.Space(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(14) })
            list.addView(line)
        }
    }

    /** The learning for Google Maps: where it stands, Maps' accuracy, the motorway pace, its six coefficients. */
    private fun showMapsLearning() {
        val learning = com.andrerinas.openheadunit.vehicle.ConsumptionLearning
        val learner = com.andrerinas.openheadunit.vehicle.ConsumptionLearner
        val state = learning.snapshot(this)
        val entries = learning.entries(this)
        learningPopup(R.string.learn_section_maps, left = {
            val summary = when {
                state.check -> getString(R.string.learn_state_check_summary)
                state.learned == 0 -> getString(R.string.learn_state_none, learner.WARMUP)
                else -> getString(R.string.learn_state_summary, state.learned, kilometres(state.km), learnDay(state.lastDay))
            }
            rowText(getString(R.string.learn_state), summary, value(learningStatus(state), null))
            val accuracy = learning.accuracy(entries)
            if (accuracy == null) {
                rowText(getString(R.string.learn_accuracy), getString(R.string.learn_accuracy_none), value("–", null))
            } else {
                val counted = entries.count { it.gapPercent != null && it.outcome in learning.COUNTED }.coerceAtMost(learning.ACCURACY_TRIPS)
                rowText(getString(R.string.learn_accuracy),
                    getString(R.string.learn_accuracy_summary, counted, accuracy.second?.let { signedPercent(it) } ?: "–"),
                    value(signedPercent(accuracy.first)) { showLearningJournal(entries, R.string.learn_journal_gap) })
            }
            val (paceNow, live) = learning.paceNow(maps = true)
            paceRow(state.paceHabit, paceNow, live, R.string.learn_pace_summary, R.string.learn_pace_usual)
        }, right = {
            coefficientGrid(state, other = false)
        }, actions = { close ->
            listOfNotNull(
                button(getString(R.string.learn_journal)) { showLearningJournal(entries, R.string.learn_journal_gap) },
                if (state.check) null else button(getString(if (state.frozen) R.string.learn_resume else R.string.learn_freeze)) {
                    learning.freeze(this, !state.frozen)
                    close()
                    showTab(selectedTab)
                    showMapsLearning()
                },
                button(getString(R.string.learn_reset), danger = true) {
                    confirmLearningReset(R.string.learn_reset_confirm) {
                        learning.reset(this)
                        com.andrerinas.openheadunit.vehicle.Mg4EnergyReporter.resend()
                        close()
                        showTab(selectedTab)
                    }
                },
                button(getString(R.string.learn_export)) { showLearningExport() },
            )
        })
    }

    /** A learning's six coefficients, two by two, each opening what it corrects ([showLearningCoefficient]). */
    private fun coefficientGrid(state: com.andrerinas.openheadunit.vehicle.ConsumptionLearner.State, other: Boolean) {
        val names = learningNames()
        pairs((0 until com.andrerinas.openheadunit.vehicle.ConsumptionLearner.N).map { k ->
            {
                val sigma = Math.round(state.sigma(k) * 100).toInt()
                val summary = when {
                    state.informed[k] == 0 -> getString(R.string.learn_coef_short_none, sigma)
                    state.informed[k] < LEARN_FEW_TRIPS -> getString(R.string.learn_coef_short_few, sigma)
                    else -> getString(R.string.learn_coef_short, sigma, state.informed[k])
                }
                rowText(getString(names[k]), summary,
                    value(multiplier(kotlin.math.exp(state.theta[k]))) { showLearningCoefficient(state, k, other) })
            }
        })
    }

    /**
     * The learning for the other apps: where it stands, the accuracy of MG4Link's figure, the
     * motorway pace, its six coefficients and its speed mix.
     */
    private fun showOtherLearning() {
        val own = com.andrerinas.openheadunit.vehicle.OwnLearning
        val learning = com.andrerinas.openheadunit.vehicle.ConsumptionLearning
        val learner = com.andrerinas.openheadunit.vehicle.ConsumptionLearner
        val state = own.snapshot(this)
        val entries = own.entries(this)
        val mix = own.mixSnapshot(this)
        learningPopup(R.string.learn_section_other, left = {
            val summary = when {
                state.check -> getString(R.string.learn_other_state_check_summary)
                state.learned == 0 -> getString(R.string.learn_other_state_none, learner.WARMUP)
                else -> getString(R.string.learn_state_summary, state.learned, kilometres(state.km), learnDay(state.lastDay))
            }
            rowText(getString(R.string.learn_state), summary, value(learningStatus(state), null))
            val accuracy = own.accuracy(entries)
            if (accuracy == null) {
                rowText(getString(R.string.learn_other_accuracy), getString(R.string.learn_accuracy_none), value("–", null))
            } else {
                val counted = entries.count { it.gapPercent != null && it.outcome in learning.COUNTED }.coerceAtMost(learning.ACCURACY_TRIPS)
                rowText(getString(R.string.learn_other_accuracy),
                    getString(R.string.learn_other_accuracy_summary, counted, accuracy.second?.let { signedPercent(it) } ?: "–"),
                    value(signedPercent(accuracy.first)) { showLearningJournal(entries, R.string.learn_journal_gap_other) })
            }
            val (paceNow, live) = learning.paceNow(maps = false)
            paceRow(state.paceHabit, paceNow, live, R.string.learn_other_pace_summary, R.string.learn_other_pace_usual)
        }, right = {
            coefficientGrid(state, other = true)
            val bands = (0 until own.MIX_BANDS).map { b -> if (mix.trips[b] > 0) multiplier(mix.factors[b]) else "–" }
            rowText(getString(R.string.learn_mix), getString(R.string.learn_mix_summary, bands[0], bands[1], bands[2]),
                value(getString(R.string.learn_details)) { showLearningMix(mix) })
        }, actions = { close ->
            listOfNotNull(
                button(getString(R.string.learn_journal)) { showLearningJournal(entries, R.string.learn_journal_gap_other) },
                if (state.check) null else button(getString(if (state.frozen) R.string.learn_resume else R.string.learn_freeze)) {
                    own.freeze(this, !state.frozen)
                    close()
                    showTab(selectedTab)
                    showOtherLearning()
                },
                button(getString(R.string.learn_reset), danger = true) {
                    confirmLearningReset(R.string.learn_other_reset_confirm) {
                        own.reset(this)
                        close()
                        showTab(selectedTab)
                    }
                },
                button(getString(R.string.learn_export)) { showLearningExport() },
            )
        })
    }

    /** The driver's pace on fast roads: the usual one ([habit], squared), the one measured now and its air correction. */
    private fun paceRow(habit: Double, paceNow: Double?, live: Double, summaryRes: Int, usualRes: Int) {
        val usual = habit.takeIf { it > 0 }?.let { kotlin.math.sqrt(it) }
        val paceSummary = when {
            usual == null -> getString(R.string.learn_pace_none)
            paceNow == null -> getString(usualRes, signedPercent((usual - 1) * 100))
            else -> getString(summaryRes, signedPercent((usual - 1) * 100), signedPercent((paceNow - 1) * 100), multiplier(live))
        }
        rowText(getString(R.string.learn_pace), paceSummary, value(paceNow?.let { signedPercent((it - 1) * 100) } ?: "–", null))
    }

    private fun confirmLearningReset(message: Int, reset: () -> Unit) {
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.learn_reset_title)
            .setMessage(message)
            .setPositiveButton(R.string.learn_reset) { _, _ -> reset() }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    /** What the speed mix does, what each band learned and how far it may go: to read, never to change. */
    private fun showLearningMix(mix: com.andrerinas.openheadunit.vehicle.OwnLearning.Mix) {
        val own = com.andrerinas.openheadunit.vehicle.OwnLearning
        val bands = listOf(R.string.learn_mix_band_low, R.string.learn_mix_band_mid, R.string.learn_mix_band_high)
        val lines = bands.indices.joinToString("\n") { b ->
            getString(R.string.learn_mix_line, getString(bands[b]), multiplier(mix.factors[b]), mix.trips[b])
        }
        val message = getString(R.string.learn_mix_detail) + "\n\n" + lines + "\n" +
            getString(R.string.learn_mix_bounds, multiplier(own.MIX_LOW), multiplier(own.MIX_HIGH))
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.learn_mix)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    /** What the learning found, without personal data, saved as a .txt file on the USB stick (or Download/). */
    private fun showLearningExport() {
        val appCtx = applicationContext
        Thread({
            val export = runCatching { com.andrerinas.openheadunit.vehicle.ConsumptionExport.collect(appCtx) }
                .onFailure { AppLog.w("MG4Link consumption learning export failed: ${it.message}") }
                .getOrNull()
            if (export == null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, R.string.learn_export_failed, Toast.LENGTH_LONG).show()
                    }
                }
                return@Thread
            }
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val fileName = "MG4Link_coefficients_$stamp.txt"
            val text = export.toString(2) + "\n"
            val onStick = com.andrerinas.openheadunit.utils.UsbStickExport.writeToStick(appCtx, fileName, text)
            val fallbackFile = if (onStick == null) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dir.isDirectory) dir.mkdirs()
                    File(dir, fileName).also {
                        it.writeText(text, Charsets.UTF_8)
                    }
                }.onFailure { AppLog.w("MG4Link consumption learning local export failed: ${it.message}") }.getOrNull()
            } else null

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    onStick != null -> {
                        val root = com.andrerinas.openheadunit.utils.UsbStickExport.stickRoots(this)
                            .firstOrNull { onStick.absolutePath.startsWith(it.absolutePath + File.separator) }
                        val shown = root?.let { onStick.absolutePath.removePrefix(it.absolutePath).trimStart('/', '\\') }
                            ?: onStick.name
                        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
                            .setTitle(R.string.learn_export_saved_title)
                            .setMessage(getString(R.string.learn_export_saved_usb, shown))
                            .setPositiveButton(android.R.string.ok, null)
                            .showLarge()
                            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
                    }
                    fallbackFile != null -> {
                        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
                            .setTitle(R.string.learn_export_saved_title)
                            .setMessage(getString(R.string.learn_export_saved_local, fallbackFile.absolutePath))
                            .setPositiveButton(android.R.string.ok, null)
                            .showLarge()
                            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
                    }
                    else -> Toast.makeText(this, R.string.learn_export_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "DaSettings-ExportLearning").start()
    }

    private fun learningNames() = listOf(R.string.learn_rolling, R.string.learn_cold, R.string.learn_air,
        R.string.learn_heat, R.string.learn_cool, R.string.learn_reserve)

    /** ×0.98, with the language's decimal mark. */
    private fun multiplier(k: Double): String = "×" + String.format(java.util.Locale.getDefault(), "%.2f", k)

    /** +1.2 % or −0.4 %, with a real minus sign. */
    private fun signedPercent(v: Double): String =
        getString(R.string.learn_percent_text, String.format(java.util.Locale.getDefault(), "%+.1f", v).replace('-', '−'))

    /** The day of a trip, kept as yyyy-MM-dd, in the language's short form. */
    private fun learnDay(day: String?): String = day?.let {
        runCatching {
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(it)
            java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(date!!)
        }.getOrNull()
    } ?: "–"

    /** The margin of caution of Maps' learning, or of the other apps' one ([other]): 0 to 5 %. */
    private fun pickLearningMargin(other: Boolean) {
        val margins = (0..com.andrerinas.openheadunit.utils.Settings.CONSUMPTION_MARGIN_MAX).toList()
        val now = if (other) settings.otherAppsMarginPercent else settings.consumptionMarginPercent
        pickOne(R.string.learn_margin, margins.map { getString(R.string.learn_percent, it) }, margins.indexOf(now)) {
            if (other) {
                settings.otherAppsMarginPercent = margins[it]
                com.andrerinas.openheadunit.vehicle.OwnLearning.onSettingsChanged(this, margin = true)
            } else {
                settings.consumptionMarginPercent = margins[it]
                com.andrerinas.openheadunit.vehicle.ConsumptionLearning.onSettingsChanged(this, margin = true)
                com.andrerinas.openheadunit.vehicle.Mg4EnergyReporter.resend()
            }
            showTab(selectedTab)
        }
    }

    /** What a coefficient corrects, where it stands and how far it may go. */
    private fun showLearningCoefficient(state: com.andrerinas.openheadunit.vehicle.ConsumptionLearner.State, k: Int, other: Boolean) {
        val learner = com.andrerinas.openheadunit.vehicle.ConsumptionLearner
        // The climate table is the one sent to Maps, or MG4Link's own for the other apps.
        val details = listOf(R.string.learn_rolling_detail, R.string.learn_cold_detail, R.string.learn_air_detail,
            if (other) R.string.learn_heat_detail_other else R.string.learn_heat_detail,
            if (other) R.string.learn_cool_detail_other else R.string.learn_cool_detail, R.string.learn_reserve_detail)
        val sigma = Math.round(state.sigma(k) * 100).toInt()
        val message = getString(details[k]) + "\n\n" +
            multiplier(kotlin.math.exp(state.theta[k])) + " · " + getString(R.string.learn_coef_summary, sigma, state.informed[k]) + "\n" +
            getString(R.string.learn_coef_bounds, multiplier(learner.LOW[k]), multiplier(learner.HIGH[k]))
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(learningNames()[k])
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    /**
     * The trips learned ([all], oldest first), newest first: day, distance, the gap at arrival of the
     * figure learned ([gapLabel]: Maps' or MG4Link's) and what became of each.
     */
    private fun showLearningJournal(all: List<com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Entry>, gapLabel: Int) {
        val entries = all.asReversed()
        val text = if (entries.isEmpty()) getString(R.string.learn_journal_empty) else entries.joinToString("\n") { e ->
            val km = String.format(java.util.Locale.getDefault(), "%.0f", e.km)
            val gap = e.gapPercent?.let { getString(gapLabel, signedPercent(it)) }
            val note = when (e.note) {
                com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Note.CAPACITY -> getString(R.string.learn_note_capacity)
                com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Note.VARIANT -> getString(R.string.learn_note_variant)
                com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Note.UNREADABLE -> getString(R.string.learn_note_unreadable)
                else -> null
            }
            listOfNotNull(learnDay(e.day), getString(R.string.learn_km, km), gap, learningOutcome(e.outcome), note).joinToString(" · ")
        }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.learn_journal)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 20f }
    }

    private fun learningOutcome(outcome: String): String = getString(when (outcome) {
        "learned" -> R.string.learn_out_learned
        "half" -> R.string.learn_out_half
        "outlier" -> R.string.learn_out_outlier
        "frozen" -> R.string.learn_out_frozen
        "changed" -> R.string.learn_out_changed
        "short" -> R.string.learn_out_short
        "gauge" -> R.string.learn_out_gauge
        "no_power" -> R.string.learn_out_no_power
        "other_version" -> R.string.learn_out_other_version
        "test_values" -> R.string.learn_out_test
        else -> R.string.learn_out_elsewhere
    })

    private fun aboutTab() {
        val advanced = settings.showAdvancedSettings
        val version = BuildConfig.VERSION_NAME.removeSuffix("-debug").removeSuffix("-phone")
        val status = otaStatus
        val available = status?.state == OtaController.State.AVAILABLE
        val summary = when (status?.state) {
            OtaController.State.CHECKING -> getString(R.string.da_update_hint_checking)
            OtaController.State.AVAILABLE -> getString(R.string.da_update_install, status.latestVersion)
            OtaController.State.UP_TO_DATE -> getString(R.string.dset_up_to_date)
            OtaController.State.FAILED -> getString(R.string.dset_update_failed)
            else -> ""
        }
        section(R.string.dset_section_app)
        rowText(getString(R.string.dset_version, getString(R.string.da_brand), version), summary,
            button(getString(if (available) R.string.dset_install else R.string.da_update)) { ota?.checkOrDownload() })
        row(R.string.dset_betas, R.string.dset_betas_summary, yesNo(ota?.isAllowBeta == true) {
            ota?.setAllowBeta(it)
        })
        section(R.string.dset_section_help)
        row(R.string.tuto_settings_title, R.string.tuto_settings_summary,
            button(getString(R.string.tuto_settings_button)) { startActivity(DaTutorialActivity.intent(this)) })
        row(R.string.dset_logs, R.string.dset_logs_summary, button(getString(R.string.dset_export)) { exportLogs() })
        if (advanced) {
            row(R.string.dset_log_record, R.string.dset_log_record_summary, yesNo(settings.exporterCaptureEnabled) {
                settings.exporterCaptureEnabled = it
                AppLog.init(settings, applicationContext)
                showTab(selectedTab)
            })
            row(R.string.compat_report, R.string.compat_report_description,
                button(getString(R.string.dset_open)) { CompatibilityReport.show(this) })
            // Diagnostic: which steering wheel keys reach MG4Link.
            val keys = SteeringKeyLog.recent().takeLast(5).joinToString(" · ").ifEmpty { "—" }
            row(R.string.dset_wheel_keys, R.string.dset_wheel_keys_summary, value(keys, null))
        }
        section(R.string.backup_section)
        row(R.string.backup_save, R.string.backup_save_summary,
            button(getString(R.string.backup_save_button)) { saveBackup() })
        row(R.string.backup_restore, R.string.backup_restore_summary,
            button(getString(R.string.backup_restore_button)) { pickBackup() })
        section(R.string.dset_section_reset)
        if (advanced) {
            row(R.string.dset_reset_settings, R.string.dset_reset_settings_summary,
                button(getString(R.string.dset_reset_settings_button), danger = true) {
                    MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
                        .setTitle(R.string.dset_reset_settings)
                        .setMessage(R.string.dset_reset_settings_message)
                        .setPositiveButton(R.string.dset_reset_settings_button) { _, _ -> resetSettings() }
                        .setNegativeButton(R.string.cancel, null)
                        .showImmersive()
                        .apply { findViewById<android.widget.TextView>(android.R.id.message)?.textSize = 24f }
                })
        }
        row(R.string.restore_allgo, R.string.dset_restore_summary, button(getString(R.string.dset_restore), danger = true) {
            MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
                .setTitle(R.string.restore_allgo)
                .setMessage(R.string.restore_allgo_message)
                .setPositiveButton(R.string.restore_allgo_confirm) { _, _ -> AllgoPackage.restoreAllgo(this) }
                .setNegativeButton(R.string.cancel, null)
                .showLarge()
        })
    }

    // --- Actions ------------------------------------------------------------------------------


    private fun batteryWaiting(battery: com.andrerinas.openheadunit.vehicle.BatteryCapacityResolver.Resolved): Boolean =
        com.andrerinas.openheadunit.vehicle.BatteryWaitPolicy.waiting(
            battery.netSource,
            com.andrerinas.openheadunit.vehicle.Mg4DashBattery.read(this)?.packChosen == true,
            com.evsuite.hardware.EVHardware.lastVehicleConfigFailure,
            android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime(),
        )

    /** While the Car tab waits for the car, redrawn once the battery is known (or the wait is over). */
    private val batteryRecheck: Runnable = object : Runnable {
        override fun run() {
            if (isFinishing || Tab.values()[selectedTab] != Tab.CAR || !settings.showAdvancedSettings) return
            val battery = com.andrerinas.openheadunit.vehicle.BatteryCapacityResolver.current(this@DaSettingsActivity)
            if (batteryWaiting(battery)) list.postDelayed(this, BATTERY_RECHECK_MS) else showTab(selectedTab)
        }
    }

    private fun variantLabel(battery: com.andrerinas.openheadunit.vehicle.BatteryCapacityResolver.Resolved): String {
        val chosen = com.andrerinas.openheadunit.vehicle.Mg4Variant.entries.firstOrNull { it.key == settings.mg4Variant }
        return chosen?.label ?: getString(R.string.dset_variant_auto,
            com.andrerinas.openheadunit.vehicle.Mg4Variant.detect((battery.netKwh * 1000).toInt()).label)
    }

    /** Sets the version and its usable capacity together; automatic follows the car for both. */
    private fun pickVariant() {
        val variants = com.andrerinas.openheadunit.vehicle.Mg4Variant.entries
        val labels = listOf(getString(R.string.dset_auto)) + variants.map { it.label }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_variant)
            .setItems(labels.toTypedArray()) { _, i ->
                if (i == 0) {
                    settings.mg4Variant = com.andrerinas.openheadunit.vehicle.Mg4Variant.AUTO
                    settings.batteryCapacityManual = false
                } else {
                    settings.mg4Variant = variants[i - 1].key
                    settings.batteryNetCapacityKwh = variants[i - 1].usableKwh
                    settings.batteryCapacityManual = true
                }
                // Shared with MG4 Dash: a choice by hand goes to both apps.
                runCatching { com.andrerinas.openheadunit.vehicle.SharedBattery.onChoice(this, variants.getOrNull(i - 1)) }
                com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    private fun editCapacity(current: Float) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.getDefault(), "%.1f", current))
            textSize = 40f
            setSelectAllOnFocus(true)
            darkInput(this)
            minWidth = dp(320)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(32), dp(16), dp(32), dp(8))
            addView(input)
        }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.battery_net_capacity_kwh)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().replace(',', '.').toFloatOrNull()?.let {
                    settings.batteryNetCapacityKwh = it.coerceIn(20f, 120f)
                    settings.batteryCapacityManual = true
                    com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
                }
                showTab(selectedTab)
            }
            .setNeutralButton(R.string.battery_auto) { _, _ ->
                settings.batteryCapacityManual = false
                settings.mg4Variant = com.andrerinas.openheadunit.vehicle.Mg4Variant.AUTO
                runCatching { com.andrerinas.openheadunit.vehicle.SharedBattery.onChoice(this, null) }
                com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    /**
     * The ABRP token, with a button that sends one reading now and says what ABRP answered.
     * [enabling]: opened by switching the option on, which only stays on once a token is saved.
     */
    private fun abrpTokenDialog(enabling: Boolean) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(settings.abrpToken)
            hint = getString(R.string.dset_abrp_token_hint)
            textSize = 30f
            setSelectAllOnFocus(true)
            darkInput(this)
            minWidth = dp(560)
        }
        val result = TextView(this).apply {
            textSize = 20f
            setTextColor(ContextCompat.getColor(context, R.color.da_text))
            setPadding(0, dp(16), 0, 0)
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(32), dp(16), dp(32), dp(8))
            addView(TextView(context).apply {
                text = getString(R.string.dset_abrp_token_summary)
                textSize = 20f
                setTextColor(ContextCompat.getColor(context, R.color.da_text))
                setPadding(0, 0, 0, dp(12))
            })
            addView(input)
            addView(result)
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_abrp_token)
            .setView(box)
            .setPositiveButton(R.string.dset_abrp_save, null)
            .setNeutralButton(R.string.dset_abrp_test, null)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { showTab(selectedTab) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val token = input.text.toString().trim()
                if (token.isEmpty()) {
                    result.text = getString(R.string.dset_abrp_token_empty)
                    return@setOnClickListener
                }
                settings.abrpToken = token
                if (enabling) settings.abrpEnabled = true
                dialog.dismiss()
            }
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener { button ->
                val token = input.text.toString().trim()
                if (token.isEmpty()) {
                    result.text = getString(R.string.dset_abrp_token_empty)
                    return@setOnClickListener
                }
                button.isEnabled = false
                result.text = getString(R.string.dset_abrp_testing)
                val key = settings.abrpApiKey
                Thread {
                    val (outcome, detail) = runCatching {
                        com.andrerinas.openheadunit.vehicle.AbrpUploader.test(this, token, key)
                    }.getOrElse {
                        com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.NO_INTERNET to (it.message ?: "")
                    }
                    runOnUiThread {
                        button.isEnabled = true
                        result.text = when (outcome) {
                            com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.ACCEPTED -> getString(R.string.dset_abrp_test_ok)
                            com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.REFUSED -> getString(R.string.dset_abrp_test_refused, detail)
                            com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.RATE_LIMITED -> getString(R.string.dset_abrp_test_rate)
                            com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.NO_INTERNET -> getString(R.string.dset_abrp_test_offline)
                            com.andrerinas.openheadunit.vehicle.AbrpUploader.Outcome.NO_CHARGE -> getString(R.string.dset_abrp_test_no_soc)
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        showFullScreen(dialog)
        largeTitle(dialog)
    }

    /** A token or key: enough of it to recognise, not enough to read off the screen. */
    private fun masked(text: String): String =
        if (text.isBlank()) getString(R.string.dset_abrp_not_set) else "••••" + text.takeLast(4)

    private fun editText(title: Int, current: String, onSave: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(current)
            textSize = 30f
            setSelectAllOnFocus(true)
            darkInput(this)
            minWidth = dp(560)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(32), dp(16), dp(32), dp(8))
            addView(input)
        }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onSave(input.text.toString().trim())
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    private fun percentOrAuto(percent: Int) = if (percent > 0) "$percent %" else getString(R.string.dset_auto)

    /**
     * A text field in a dialog, readable on its dark background: the field is made with the
     * activity's context, whose theme would draw the typed text in black.
     */
    private fun darkInput(input: android.widget.EditText) {
        input.setTextColor(ContextCompat.getColor(this, R.color.da_text))
        input.setHintTextColor(ContextCompat.getColor(this, R.color.da_muted))
        input.backgroundTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.da_accent))
        input.highlightColor = ContextCompat.getColor(this, R.color.da_border)
    }

    /** A battery % typed by hand within [range]; Automatic (0) leaves Google's own value. Sent to Maps at once. */
    private fun editPercent(title: Int, current: Int, range: IntRange, onSave: (Int) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            if (current > 0) setText(current.toString())
            hint = "${range.first} – ${range.last} %"
            textSize = 40f
            setSelectAllOnFocus(true)
            darkInput(this)
            minWidth = dp(320)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(32), dp(16), dp(32), dp(8))
            addView(input)
        }
        fun save(value: Int) {
            onSave(value)
            // Maps hears it at once only when it is the connected phone's own value.
            if (editingLivePhone()) com.andrerinas.openheadunit.aap.protocol.messages.EvTripSettingsEvent.sendCurrent(this)
            showTab(selectedTab)
        }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val typed = input.text.toString().trim().toIntOrNull()
                // Empty or 0 means Automatic; any other number is brought into the range.
                save(if (typed == null || typed == 0) 0 else typed.coerceIn(range))
            }
            .setNeutralButton(R.string.dset_auto) { _, _ -> save(0) }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    private fun editSoh(current: Float) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.getDefault(), "%.1f", current))
            textSize = 40f
            setSelectAllOnFocus(true)
            darkInput(this)
            minWidth = dp(320)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(32), dp(16), dp(32), dp(8))
            addView(input)
        }
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.battery_soh_percent)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().replace(',', '.').toFloatOrNull()?.let {
                    settings.batteryStateOfHealthPercent = it.coerceIn(1f, 100f)
                    settings.batterySohManual = true
                    com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
                }
                showTab(selectedTab)
            }
            .setNeutralButton(R.string.battery_auto) { _, _ ->
                settings.batterySohManual = false
                com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    /** Battery, version and Maps model back to what the car says. */
    private fun resetBattery() {
        settings.batteryCapacityManual = false
        settings.batterySohManual = false
        settings.mg4Variant = com.andrerinas.openheadunit.vehicle.Mg4Variant.AUTO
        runCatching { com.andrerinas.openheadunit.vehicle.SharedBattery.onChoice(this, null) }
        com.andrerinas.openheadunit.vehicle.BatteryCapacityMeter.clear(this)
        com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
        showTab(selectedTab)
    }

    private fun pickPreheatLead() {
        val minutes = (5..60 step 5).toList()
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_preheat_lead)
            .setItems(minutes.map { getString(R.string.dset_minutes, it) }.toTypedArray()) { _, i ->
                settings.batteryPreheatMinutes = minutes[i]
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    private fun bondedPhoneNames(): Map<String, String> = try {
        BluetoothHelper.getBluetoothAdapter(this)?.bondedDevices.orEmpty()
            .map { it.address to it.name }
            .sortedBy { (address, name) -> name ?: address }
            .associate { (address, name) -> address to (name ?: getString(R.string.da_device)) }
    } catch (_: SecurityException) {
        emptyMap()
    }

    private fun phonesLabel(): String {
        val names = bondedPhoneNames()
        val chosen = settings.autoStartBluetoothDeviceMacs.mapNotNull { names[it] }
        return chosen.joinToString(", ").ifBlank {
            settings.autoStartBluetoothDeviceName.ifBlank { getString(R.string.dset_phone_none) }
        }
    }

    /** The phones to connect, ticked, and their order: the first one present goes wireless. */
    private fun pickPhone() {
        val names = bondedPhoneNames()
        if (names.isEmpty()) {
            Toast.makeText(this, R.string.da_no_paired, Toast.LENGTH_LONG).show()
            return
        }
        var chosen = settings.autoStartBluetoothDeviceMacs.filter { it in names }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun arrow(text: String, enabled: Boolean, onClick: () -> Unit) = TextView(this).apply {
            this.text = text
            textSize = 30f
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, if (enabled) R.color.da_accent else R.color.da_muted))
            isEnabled = enabled
            setOnClickListener { onClick() }
        }
        fun render() {
            box.removeAllViews()
            box.addView(TextView(this).apply {
                setText(R.string.dset_phones_hint)
                textSize = 18f
                setTextColor(ContextCompat.getColor(context, R.color.da_muted))
                setPadding(0, 0, 0, dp(8))
            })
            val others = names.keys.filter { it !in chosen }
            (chosen + others).forEach { mac ->
                val rank = chosen.indexOf(mac)
                box.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(72)
                    addView(android.widget.CheckBox(context).apply {
                        isChecked = rank >= 0
                        text = if (rank >= 0) "${rank + 1}.  ${names[mac]}" else names[mac]
                        textSize = 22f
                        setTextColor(ContextCompat.getColor(context, R.color.da_text))
                        setOnCheckedChangeListener { _, on ->
                            chosen = if (on) chosen + mac else chosen - mac
                            render()
                        }
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    if (rank >= 0) {
                        addView(arrow("▲", rank > 0) {
                            chosen = com.andrerinas.openheadunit.connection.PhonePriority.move(chosen, mac, -1)
                            render()
                        }, LinearLayout.LayoutParams(dp(72), dp(72)))
                        addView(arrow("▼", rank < chosen.lastIndex) {
                            chosen = com.andrerinas.openheadunit.connection.PhonePriority.move(chosen, mac, 1)
                            render()
                        }, LinearLayout.LayoutParams(dp(72), dp(72)))
                    }
                })
            }
        }
        render()
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_phones)
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val macs = LinkedHashSet(chosen)
                settings.autoStartBluetoothDeviceMacs = macs
                settings.autoStartBluetoothDeviceName = chosen.firstOrNull()?.let { names[it] }.orEmpty()
                Settings.syncAutoStartBtMacsToDeviceStorage(this, macs)
                showTab(selectedTab)
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
    }

    private fun copyTripsToUsb() {
        Thread {
            val moved = com.andrerinas.openheadunit.vehicle.TripRecorder.moveToUsb(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this,
                    if (moved == null) getString(R.string.trip_copy_failed)
                    else getString(R.string.trip_copied, moved.count) + "\n" + moved.folder,
                    Toast.LENGTH_LONG).show()
                showTab(selectedTab)
            }
        }.start()
    }

    /**
     * Onto a USB stick when one is plugged in (the last five logs: the one of a failed attempt is
     * often not the current one), which is where they have to end up to leave the car. Without a
     * stick, the current log is copied to Download/, keeping only the last few exported copies.
     */
    private val cachedTileLenderInstalled: Boolean by lazy {
        com.andrerinas.openheadunit.aap.ProjectionTileService.lenderInstalled(packageManager, packageName)
    }

    private fun exportLogs() {
        val source = AppLog.currentLogFile ?: AppLog.lastLogFile
        if (source == null || !source.exists()) {
            Toast.makeText(this, R.string.dset_logs_none, Toast.LENGTH_LONG).show()
            return
        }
        val appCtx = applicationContext
        Thread({
            val recent = (source.parentFile?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }.orEmpty().toList() + source)
                .distinct().sortedByDescending { it.lastModified() }.take(5)
            val onStick = com.andrerinas.openheadunit.utils.UsbStickExport.copyToStick(
                appCtx, recent.map { EXPORT_PREFIX + it.name to it })
            val target = onStick ?: runCatching {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                File(dir, EXPORT_PREFIX + source.name).also {
                    source.copyTo(it, overwrite = true)
                    pruneExports(dir)
                }
            }.getOrNull()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this,
                        getString(R.string.dset_logs_saved, (target ?: source).absolutePath), Toast.LENGTH_LONG).show()
                }
            }
        }, "DaSettings-ExportLogs").start()
    }

    /** Exported copies in [dir] beyond the newest [KEEP_EXPORTS] are deleted. */
    private fun pruneExports(dir: File) {
        dir.listFiles { f -> f.isFile && f.name.startsWith(EXPORT_PREFIX) }.orEmpty()
            .sortedByDescending { it.lastModified() }.drop(KEEP_EXPORTS).forEach { it.delete() }
    }

    // --- Rows and controls --------------------------------------------------------------------

    /** The phone reads this setting when it connects: ask to reconnect if a session is running. */
    private fun appliesOnReconnect() {
        if (App.provide(this).commManager.isConnected) reconnectNeeded = true
    }

    /** The same for a phone's own setting: another phone's wait for that phone to connect (#90). */
    private fun phoneAppliesOnReconnect() {
        if (editingLivePhone()) appliesOnReconnect()
    }

    /** A line of explanation between rows. */
    private fun note(text: Int) {
        list.addView(TextView(this).apply {
            this.text = getString(text)
            textSize = 19f
            setTextColor(ContextCompat.getColor(context, R.color.da_muted))
            setPadding(dp(8), dp(20), dp(8), dp(4))
        })
    }

    private fun row(title: Int, summary: Int, control: View) = rowText(getString(title), getString(summary), control)

    private fun rowText(title: CharSequence, summary: String, control: View) {
        val v = layoutInflater.inflate(R.layout.da_settings_row, list, false)
        v.findViewById<TextView>(R.id.row_title).text = title
        v.findViewById<TextView>(R.id.row_summary).apply {
            text = summary
            visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        }
        v.findViewById<FrameLayout>(R.id.row_control).addView(control)
        // A value row (text with ›) reacts across its whole width: on the car's screen the text
        // alone is a small target (#17). Buttons and choices keep their own targets.
        if (control is TextView && control !is android.widget.Button && control.hasOnClickListeners()) {
            v.setOnClickListener { control.performClick() }
            val ripple = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                v.foreground = ContextCompat.getDrawable(this, ripple.resourceId)
            }
        }
        list.addView(v)
    }

    /** Every setting back to its default; what was learned or set up with the phone stays. */
    private fun resetSettings() {
        // The dongle option holds the car's Bluetooth back while it is on: give it back first.
        if (settings.dongleBluetoothGuard) {
            com.andrerinas.openheadunit.utils.DongleBluetoothGuard.onSettingChanged(this, false)
        }
        val cleared = settings.resetToDefaults()
        Settings.syncAutoStartOnBootToDeviceStorage(this, Settings.startsWithCar(this))
        AppLog.i("DaSettings: $cleared settings reset to their defaults")
        Toast.makeText(this, R.string.dset_reset_settings_done, Toast.LENGTH_LONG).show()
        recreate()
    }

    /** The whole configuration written to the USB stick: settings, phones, what was learned of the car. */
    private fun saveBackup() {
        Thread {
            val file = runCatching { com.andrerinas.openheadunit.utils.ConfigBackup.save(this) }
                .onFailure { AppLog.w("ConfigBackup: not saved: ${it.message}") }.getOrNull()
            val stick = com.andrerinas.openheadunit.utils.UsbStickExport.stickRoots(this).isNotEmpty()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    file != null -> showBackupSaved(file)
                    !stick -> Toast.makeText(this, R.string.backup_no_stick, Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(this, R.string.backup_save_failed, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Where the backup went, from the stick's root: MG4Link's own folder on it when the root refused it. */
    internal fun showBackupSaved(file: File): androidx.appcompat.app.AlertDialog {
        val root = com.andrerinas.openheadunit.utils.UsbStickExport.stickRoots(this)
            .firstOrNull { file.absolutePath.startsWith(it.absolutePath + File.separator) }
        val shown = root?.let { file.absolutePath.removePrefix(it.absolutePath).trimStart('/', '\\') } ?: file.name
        return MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.backup_saved_title)
            .setMessage(getString(R.string.backup_saved, shown))
            .setPositiveButton(android.R.string.ok, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    private fun pickBackup() {
        Thread {
            val found = runCatching { com.andrerinas.openheadunit.utils.ConfigBackup.found(this) }
                .onFailure { AppLog.w("ConfigBackup: not read: ${it.message}") }.getOrDefault(emptyList())
            val stick = com.andrerinas.openheadunit.utils.UsbStickExport.stickRoots(this).isNotEmpty()
            runOnUiThread { if (!isFinishing && !isDestroyed) showBackups(found, stick) }
        }.start()
    }

    /** The backups found on the stick: the only one at once, else a list, newest first. */
    internal fun showBackups(found: List<com.andrerinas.openheadunit.utils.ConfigBackup.Found>, stick: Boolean) {
        when {
            found.isEmpty() -> Toast.makeText(this, if (stick) R.string.backup_none else R.string.backup_no_stick, Toast.LENGTH_LONG).show()
            found.size == 1 -> showRestore(found[0])
            else -> pickOne(R.string.backup_pick, found.map { backupLabel(it.summary) }, -1) { showRestore(found[it]) }
        }
    }

    private fun backupDate(savedAt: Long): String =
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT,
            resources.configuration.locales[0]).format(java.util.Date(savedAt))

    private fun backupLabel(s: com.andrerinas.openheadunit.utils.ConfigBackup.Summary): String =
        getString(R.string.backup_item, backupDate(s.savedAt), shownVersion(s.version))

    private fun shownVersion(version: String) = version.removeSuffix("-debug").removeSuffix("-phone")

    /**
     * What a backup holds, ticked to be put back: the settings with the phones', and what was
     * learned of the car. Restore stays greyed out with nothing ticked.
     */
    internal fun showRestore(found: com.andrerinas.openheadunit.utils.ConfigBackup.Found): androidx.appcompat.app.AlertDialog {
        val s = found.summary
        if (s.newer) {
            return MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
                .setTitle(R.string.backup_restore_title)
                .setMessage(R.string.backup_newer)
                .setPositiveButton(android.R.string.ok, null)
                .showLarge()
                .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        box.addView(TextView(this).apply {
            text = getString(R.string.backup_restore_message, backupDate(s.savedAt), shownVersion(s.version))
            textSize = 20f
            setTextColor(ContextCompat.getColor(context, R.color.da_muted))
            setPadding(0, 0, 0, dp(12))
        })
        val parts = mutableListOf<android.widget.CheckBox>()
        fun option(title: Int, detail: String): android.widget.CheckBox {
            val check = android.widget.CheckBox(this).apply {
                setText(title)
                isChecked = true
                textSize = 22f
                minimumHeight = dp(64)
                setTextColor(ContextCompat.getColor(context, R.color.da_text))
                buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.da_accent))
                setOnCheckedChangeListener { _, _ ->
                    dialog?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.isEnabled = parts.any { it.isChecked }
                }
            }
            parts += check
            box.addView(check)
            box.addView(TextView(this).apply {
                text = detail
                textSize = 18f
                setTextColor(ContextCompat.getColor(context, R.color.da_muted))
                // Under the box's text, not under the box itself.
                setPadding(dp(44), 0, 0, dp(12))
            })
            return check
        }
        val settingsPart = option(R.string.backup_part_settings, getString(R.string.backup_part_settings_detail, s.phones))
        val learnedPart = option(R.string.backup_part_learned,
            getString(R.string.backup_part_learned_detail, s.mapsTrips, s.otherTrips, s.capacitySamples))
        dialog = MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.backup_restore_title)
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.backup_restore_button) { _, _ ->
                restoreBackup(found, buildSet {
                    if (settingsPart.isChecked) add(com.andrerinas.openheadunit.utils.ConfigBackup.Part.SETTINGS)
                    if (learnedPart.isChecked) add(com.andrerinas.openheadunit.utils.ConfigBackup.Part.LEARNED)
                })
            }
            .setNegativeButton(R.string.cancel, null)
            .showLarge()
        lastPopup = dialog
        return dialog
    }

    /** [parts] of the backup put back, then what reads them told, as after a reset of the settings. */
    private fun restoreBackup(found: com.andrerinas.openheadunit.utils.ConfigBackup.Found,
                              parts: Set<com.andrerinas.openheadunit.utils.ConfigBackup.Part>) {
        if (parts.isEmpty()) return
        val withSettings = com.andrerinas.openheadunit.utils.ConfigBackup.Part.SETTINGS in parts
        val appCtx = applicationContext
        Thread({
            if (withSettings && settings.dongleBluetoothGuard) {
                com.andrerinas.openheadunit.utils.DongleBluetoothGuard.onSettingChanged(appCtx, false)
            }
            val outcome = runCatching { com.andrerinas.openheadunit.utils.ConfigBackup.restore(appCtx, found.json, parts) }
                .onFailure { AppLog.w("ConfigBackup: not restored: ${it.message}") }
                .getOrDefault(com.andrerinas.openheadunit.utils.ConfigBackup.Outcome.PARTLY)
            if (withSettings) {
                if (settings.dongleBluetoothGuard) com.andrerinas.openheadunit.utils.DongleBluetoothGuard.onSettingChanged(appCtx, true)
                Settings.syncAutoStartOnBootToDeviceStorage(appCtx, Settings.startsWithCar(appCtx))
                Settings.syncAutoStartOnUsbToDeviceStorage(appCtx, settings.autoStartOnUsb)
                Settings.syncAutoStartBtMacsToDeviceStorage(appCtx, settings.autoStartBluetoothDeviceMacs)
                AppLog.init(settings, appCtx)
            }
            com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.refresh()
            com.andrerinas.openheadunit.vehicle.Mg4EnergyReporter.resend()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (outcome == com.andrerinas.openheadunit.utils.ConfigBackup.Outcome.NOT_READ) {
                    Toast.makeText(this, R.string.backup_restore_failed, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                if (withSettings) {
                    appliesOnReconnect()
                    learningOptionOff(false)
                }
                val restored = outcome == com.andrerinas.openheadunit.utils.ConfigBackup.Outcome.RESTORED
                Toast.makeText(this, if (restored) R.string.backup_restored else R.string.backup_restore_partly, Toast.LENGTH_LONG).show()
                recreate()
            }
        }, "DaSettings-RestoreBackup").start()
    }

    /** The warning shown before the experimental option to keep the car's Wi-Fi is turned on. */
    internal fun keepCarWifiDialog(): androidx.appcompat.app.AlertDialog =
        MaterialAlertDialogBuilder(this, R.style.DarkAlertDialog)
            .setTitle(R.string.dset_keep_car_wifi)
            .setMessage(R.string.dset_keep_car_wifi_explain)
            .setPositiveButton(R.string.dset_keep_car_wifi_enable) { _, _ -> settings.keepCarWifi = true }
            .setNegativeButton(R.string.cancel, null)
            .showImmersive()
            .apply { findViewById<android.widget.TextView>(android.R.id.message)?.textSize = 24f }

    /**
     * Shows a dialog without bringing back the status bar and the car's sidebar: its window is
     * made full screen before it can take the focus, as the settings screen itself is.
     */
    private fun MaterialAlertDialogBuilder.showImmersive(): androidx.appcompat.app.AlertDialog = showLarge()

    private fun yesNo(on: Boolean, onChange: (Boolean) -> Unit): View =
        choices(listOf(getString(R.string.dset_no), getString(R.string.dset_yes)), if (on) 1 else 0) { onChange(it == 1) }

    private fun choices(labels: List<CharSequence>, selected: Int, onChange: (Int) -> Unit): View {
        val accent = ContextCompat.getColor(this, R.color.da_accent)
        val surface = ContextCompat.getColor(this, R.color.da_surface)
        val dark = ContextCompat.getColor(this, R.color.da_background)
        val text = ContextCompat.getColor(this, R.color.da_text)
        val group = MaterialButtonToggleGroup(this).apply { isSingleSelection = true }
        val buttons = labels.mapIndexed { i, label ->
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                this.text = label
                isAllCaps = false
                textSize = 21f
                minWidth = dp(130)
                minimumHeight = dp(72)
                strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.da_border))
            }.also { group.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(72))) }
        }
        fun paint(sel: Int) = buttons.forEachIndexed { i, b ->
            b.backgroundTintList = ColorStateList.valueOf(if (i == sel) accent else surface)
            b.setTextColor(if (i == sel) dark else text)
        }
        paint(selected)
        buttons.forEachIndexed { i, b ->
            b.setOnClickListener {
                paint(i)
                onChange(i)
            }
        }
        return group
    }

    private fun value(text: String, onClick: (() -> Unit)?): View = TextView(this).apply {
        this.text = if (onClick != null) "$text  ›" else text
        textSize = 21f
        setTextColor(ContextCompat.getColor(context, R.color.da_accent))
        setPadding(dp(16), dp(20), dp(8), dp(20))
        if (onClick != null) setOnClickListener { onClick() }
    }

    private fun button(text: String, danger: Boolean = false, onClick: () -> Unit): View = MaterialButton(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 20f
        minWidth = dp(200)
        minimumHeight = dp(72)
        cornerRadius = dp(22)
        setTextColor(if (danger) 0xFFFFFFFF.toInt() else ContextCompat.getColor(context, R.color.da_background))
        backgroundTintList = ColorStateList.valueOf(
            if (danger) 0xFFB3404A.toInt() else ContextCompat.getColor(context, R.color.da_accent))
        setOnClickListener { onClick() }
    }

    /** -50 % … +200 % around the music level, in 5 % steps (the +75 % default sits between two 10 % steps). */
    /** The voice level: its value on the left, the slider with its marks every 50 % below it. */
    private fun level(offset: Int, onChange: (Int) -> Unit): View {
        val accentColor = ContextCompat.getColor(this, R.color.da_accent)
        val shown = TextView(this).apply {
            textSize = 22f
            setTextColor(accentColor)
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            minWidth = dp(110)
        }
        fun label(v: Int) = if (v == 0) "0 %" else "%+d %%".format(v)
        val slider = Slider(this).apply {
            valueFrom = -50f
            valueTo = Settings.MAX_VOICE_VOLUME_OFFSET.toFloat()
            stepSize = 5f
            value = (offset.coerceIn(-50, Settings.MAX_VOICE_VOLUME_OFFSET) / 5 * 5).toFloat()
            isTickVisible = false
            val accent = ColorStateList.valueOf(accentColor)
            thumbTintList = accent
            trackActiveTintList = accent
            trackInactiveTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.da_border))
            setLabelFormatter { v -> label(v.toInt()) }
            addOnChangeListener { _, v, fromUser ->
                shown.text = label(v.toInt())
                if (fromUser) onChange(v.toInt())
            }
        }
        shown.text = label(slider.value.toInt())
        // The end labels are wider than the track's margin: the marks reach past the slider.
        val overhang = dp(28)
        val marks = SliderMarks(this, slider, overhang, (-50..Settings.MAX_VOICE_VOLUME_OFFSET step 50).toList(), ::label)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(slider, LinearLayout.LayoutParams(dp(480), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = overhang
                marginEnd = overhang
            })
            addView(marks, LinearLayout.LayoutParams(dp(480) + 2 * overhang, dp(28)))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(shown)
            addView(column, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            })
        }
    }

    /** Labels under a slider, each centred on the point of the track it names. */
    private class SliderMarks(
        context: Context,
        private val slider: Slider,
        private val overhang: Int,
        private val values: List<Int>,
        private val label: (Int) -> String,
    ) : View(context) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.da_muted)
            textSize = 17f * resources.displayMetrics.scaledDensity
            textAlign = android.graphics.Paint.Align.CENTER
        }
        private val tick = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.da_border)
            strokeWidth = 2f * resources.displayMetrics.density
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val start = (overhang + slider.trackSidePadding).toFloat()
            val end = (width - overhang - slider.trackSidePadding).toFloat()
            val span = slider.valueTo - slider.valueFrom
            values.forEach { v ->
                val x = start + (end - start) * (v - slider.valueFrom) / span
                canvas.drawLine(x, 0f, x, 6f * resources.displayMetrics.density, tick)
                canvas.drawText(label(v), x, height - 4f * resources.displayMetrics.density, paint)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val SECTION_TAG = "section"
        private const val EXPORT_PREFIX = "MG4Link-"
        private const val KEEP_EXPORTS = 3
        private const val BATTERY_RECHECK_MS = 3_000L

        /**
         * Set when a setting that the phone only reads at connection time changed during a session;
         * the projection screen offers to reconnect when it comes back.
         */
        @Volatile var reconnectNeeded = false

        const val EXTRA_TAB = "tab"
        const val TAB_CONNECTION = 0
        const val TAB_DISPLAY = 1
        const val TAB_SOUND = 2
        const val TAB_CAR = 3
        const val TAB_MAPS = 4
        const val TAB_NAVIGATION = 5
        const val TAB_ABOUT = 6
        private const val KEY_TAB = "tab"
        private const val DPI_SMALL = 200
        private const val DPI_AUTO = 0
        private const val DPI_LARGE = 260

        /** The tab open last, kept while the app runs: a restart (car start) opens the first one. */
        private var lastTab = 0

        /** Opens on [tab], or on the tab used last when none is given. */
        fun intent(context: Context, tab: Int? = null): Intent =
            Intent(context, DaSettingsActivity::class.java).apply { tab?.let { putExtra(EXTRA_TAB, it) } }
    }
}

/** The dialog's title, sized for the car's screen: the dialog theme leaves it at the phone size. */
internal fun largeTitle(dialog: android.app.Dialog) {
    dialog.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)?.textSize = 32f
}

/**
 * Shows the dialog with a title sized for the car's screen, without bringing back the status bar
 * and the car's sidebar.
 */
internal fun com.google.android.material.dialog.MaterialAlertDialogBuilder.showLarge(): androidx.appcompat.app.AlertDialog =
    create().also { showFullScreen(it); largeTitle(it) }

/**
 * Shows [dialog] full screen, as the settings screen is: its window is made immersive before it
 * can take the focus, so the bars never come back while it is open.
 */
internal fun showFullScreen(dialog: android.app.Dialog) {
    val window = dialog.window
    window?.setFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    @Suppress("DEPRECATION")
    window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
    window?.let { SystemUI.applyWindow(it, Settings.FullscreenMode.IMMERSIVE) }
    dialog.show()
    window?.let {
        SystemUI.applyWindow(it, Settings.FullscreenMode.IMMERSIVE)
        it.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        it.decorView.requestLayout()
    }
}

/** A learning's popup, as a share of the screen's width. */
private const val POPUP_WIDTH = 0.98f

/** Below this many trips informing a coefficient, the screen says there is little data. */
private const val LEARN_FEW_TRIPS = 3
