package com.andrerinas.openheadunit.main

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.CarPlayCoexistence
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.ota.OtaController
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.PhoneProfiles
import com.andrerinas.openheadunit.utils.Settings
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The car's standby screen. Wireless pairing is the primary path; USB remains a fallback. */
class HomeFragment : Fragment() {
    private val app get() = App.provide(requireContext())
    private var activeDialog: androidx.appcompat.app.AlertDialog? = null
    private var ota: OtaController? = null
    private val bluetoothPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) connectWireless()
        else showBluetoothHelp(R.string.bt_permission_denied)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.da_home, container, false)

    override fun onViewCreated(view: View, state: Bundle?) {
        view.findViewById<TextView>(R.id.home_version).text =
            BuildConfig.VERSION_NAME.removeSuffix("-debug").removeSuffix("-phone")
        view.findViewById<View>(R.id.home_main_button).setOnClickListener {
            if (app.commManager.isConnected) openProjection()
            else connectFromUser()
        }
        view.findViewById<View>(R.id.home_settings).setOnClickListener {
            startActivity(DaSettingsActivity.intent(requireContext()))
        }
        val updateHint = view.findViewById<TextView>(R.id.home_update_hint)
        ota = OtaController(requireActivity()).also { controller ->
            controller.setStateListener { status -> updateHint.text = updateText(requireContext(), status) }
        }
        view.findViewById<View>(R.id.home_update).setOnClickListener { ota?.checkOrDownload() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(app.commManager.connectionState, AapService.phoneHotspotServerWedged) { state, wedged ->
                    state to wedged
                }.collect { (state, wedged) ->
                    val connected = state is CommManager.ConnectionState.TransportStarted
                    val phone = app.settings.autoStartBluetoothDeviceName
                    view.findViewById<TextView>(R.id.home_state).text = when {
                        connected && phone.isNotBlank() -> getString(R.string.dhome_connected, phone)
                        connected -> getString(R.string.dhome_connected_generic)
                        state is CommManager.ConnectionState.Disconnected -> getString(R.string.dhome_waiting)
                        else -> getString(R.string.dhome_connecting)
                    }
                    view.findViewById<TextView>(R.id.home_state_hint).setText(
                        when {
                            connected -> R.string.dhome_connected_hint
                            wedged && state is CommManager.ConnectionState.Disconnected -> R.string.dhome_phone_hotspot_restart_server
                            else -> R.string.dhome_waiting_hint
                        }
                    )
                    view.findViewById<TextView>(R.id.home_main_label).setText(
                        if (app.commManager.isConnected) R.string.da_open else R.string.da_connect)
                }
            }
        }
        if (Settings.startsWithCar(requireContext())) {
            ContextCompat.startForegroundService(requireContext(), Intent(requireContext(), AapService::class.java))
        }
    }

    private fun openProjection() {
        startActivity(AapProjectionActivity.intent(requireContext()).apply {
            putExtra(AapProjectionActivity.EXTRA_FOCUS, true)
        })
    }

    /**
     * Prefer the phone already linked over Bluetooth — no picker. Only ask when several phones
     * are connected at once and none is the remembered auto-start device.
     */
    private fun connectWireless() {
        val adapter = BluetoothHelper.getBluetoothAdapter(requireContext())
        try {
            if (adapter == null || !adapter.isEnabled) {
                showBluetoothHelp(R.string.da_bluetooth_off)
                return
            }
            val bonded = filterNonAppleDevices(adapter.bondedDevices.orEmpty())
            if (bonded.isEmpty()) {
                showBluetoothHelp(R.string.da_no_paired)
                return
            }
            if (BluetoothHelper.anyConnectedDeviceState(requireContext()) == false) {
                // No phone linked over Bluetooth: wake the remembered one, the driver's first
                // choice, as the watchdog does. The poke opens the Bluetooth link itself. Only
                // a car with no remembered phone still needs to be paired by hand.
                val remembered = app.settings.autoStartBluetoothDeviceMacs.filter { wirelessAllowed(it) }
                    .firstNotNullOfOrNull { mac -> bonded.firstOrNull { it.address == mac } }
                if (remembered != null) {
                    AppLog.i("Connect: no phone linked over Bluetooth - waking ${remembered.address}")
                    startNativeAa(remembered)
                } else if (app.settings.autoStartBluetoothDeviceMacs.any { mac -> bonded.any { it.address == mac } }) {
                    // Remembered and paired, but set to USB only (#90).
                    Toast.makeText(requireContext(), R.string.dhome_phones_usb_only, Toast.LENGTH_LONG).show()
                } else {
                    showBluetoothHelp(R.string.da_no_connected_bluetooth)
                }
                return
            }

            // Exclude paired Apple devices (CarPlay) and phones whose own settings say USB only (#90).
            val connected = BluetoothHelper.connectedBondedDevices(requireContext())
            when (val plan = selectWirelessConnectPlan(
                bonded = bonded,
                connected = connected,
                rememberedMacs = app.settings.autoStartBluetoothDeviceMacs,
                wirelessAllowed = ::wirelessAllowed,
            )) {
                is WirelessConnectPlan.Direct -> startNativeAa(plan.device)
                is WirelessConnectPlan.Choose -> {
                    activeDialog?.dismiss()
                    activeDialog = MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
                        .setTitle(R.string.da_connect)
                        .setItems(plan.choices.map { it.name ?: getString(R.string.da_device) }.toTypedArray()) { _, index ->
                            startNativeAa(plan.choices[index])
                        }
                        .setNeutralButton(R.string.da_pair) { _, _ -> openBluetoothSettings() }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
                WirelessConnectPlan.AllUsbOnly -> {
                    Toast.makeText(requireContext(), R.string.dhome_phones_usb_only, Toast.LENGTH_LONG).show()
                }
            }
        } catch (_: SecurityException) {
            showBluetoothHelp(R.string.bt_permission_denied)
        }
    }
    /** Whether the phone at [address] may go wireless when the driver asks: not one set to USB only (#90). */
    private fun wirelessAllowed(address: String): Boolean =
        PhoneProfiles.allowsWireless(requireContext(), address, userAsked = true)

    private fun startNativeAa(device: BluetoothDevice) {
        if (CarPlayCoexistence.isAppleBluetoothDevice(device)) {
            AppLog.w("Connect: ignoring Apple Bluetooth device ${device.address}")
            showBluetoothHelp(R.string.da_no_paired)
            return
        }
        val address = device.address
        // Remember this phone so the next Bluetooth ACL_CONNECTED auto-starts without a tap.
        val macs = app.settings.autoStartBluetoothDeviceMacs
        if (address !in macs) {
            val name = try {
                device.name
            } catch (_: SecurityException) {
                showBluetoothHelp(R.string.bt_permission_denied)
                return
            }
            val updated = macs + address
            app.settings.autoStartBluetoothDeviceMacs = updated
            app.settings.autoStartBluetoothDeviceName = name ?: "Unknown Device"
            Settings.syncAutoStartBtMacsToDeviceStorage(requireContext(), updated)
        }
        (activity as? MainActivity)?.beginAutoConnect(
            "native wireless $address", MainActivity.ConnectionUiMode.PILL)
        ContextCompat.startForegroundService(requireContext(), Intent(requireContext(), AapService::class.java).apply {
            action = AapService.ACTION_NATIVE_AA_POKE
            putExtra(AapService.EXTRA_MAC, address)
        })
    }

    private fun showBluetoothHelp(message: Int) {
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
            .setTitle(R.string.da_pair).setMessage(message)
            .setPositiveButton(R.string.da_system_settings) { _, _ -> openBluetoothSettings() }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun openBluetoothSettings() {
        try { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: android.content.ActivityNotFoundException) {
            startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
        }
    }

    private fun connectFromUser() {
        if (app.settings.phoneHotspotMode) {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), AapService::class.java).setAction(AapService.ACTION_PHONE_HOTSPOT_CONNECT)
            )
            val carWirelessEnabled = FirmwareCompat.wirelessPossible(requireContext()) &&
                (app.settings.connectionModes.contains(com.andrerinas.openheadunit.utils.Settings.ConnectionMode.WIFI) ||
                    com.andrerinas.openheadunit.utils.PhoneProfiles.anyWireless(requireContext()))
            if (!carWirelessEnabled) {
                Toast.makeText(requireContext(), R.string.dhome_phone_hotspot_connecting, Toast.LENGTH_SHORT).show()
                return
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            connectWireless()
        }
    }

    private fun refreshFirmwareWarning() {
        val banner = view?.findViewById<TextView>(R.id.home_firmware_warning) ?: return
        val text = if (app.settings.knownPhoneHotspotSsids.isNotEmpty()) null
            else FirmwareCompat.warning(requireContext(), com.evsuite.hardware.FirmwareInfo.getDetectedString())
        if (text != null) {
            banner.text = text
            banner.visibility = View.VISIBLE
            banner.setOnClickListener { showPhoneHotspotGuide() }
        } else {
            banner.visibility = View.GONE
            banner.setOnClickListener(null)
        }
    }

    private fun showPhoneHotspotGuide() {
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
            .setTitle(R.string.dset_phone_hotspot_info_title)
            .setMessage(R.string.dset_phone_hotspot_info_body)
            .setPositiveButton(android.R.string.ok, null)
            .showLarge()
            .apply { findViewById<TextView>(android.R.id.message)?.textSize = 22f }
    }

    override fun onResume() {
        super.onResume()
        refreshFirmwareWarning()
        // MG4Dash's Android Auto button: connect as the Connect phone button would.
        if ((activity as? MainActivity)?.takeDashConnect() == true && !app.commManager.isConnected) connectFromUser()
        // Also after Settings, where the beta option may have changed.
        ota?.checkOnStartup()
    }

    override fun onPause() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onPause()
    }

    override fun onDestroyView() {
        ota?.stop()
        ota = null
        super.onDestroyView()
    }

    internal sealed class WirelessConnectPlan {
        data class Direct(val device: BluetoothDevice) : WirelessConnectPlan()
        data class Choose(val choices: List<BluetoothDevice>) : WirelessConnectPlan()
        object AllUsbOnly : WirelessConnectPlan()
    }

    internal companion object {
        /** Excludes paired Apple devices (iPhone/iPad) so MG4Link never selects or remembers one. */
        fun filterNonAppleDevices(
            devices: Collection<BluetoothDevice>,
            isAppleDevice: (BluetoothDevice) -> Boolean = { CarPlayCoexistence.isAppleBluetoothDevice(it) },
        ): List<BluetoothDevice> = devices.filterNot(isAppleDevice)

        fun selectWirelessConnectPlan(
            bonded: Collection<BluetoothDevice>,
            connected: Collection<BluetoothDevice>,
            rememberedMacs: Collection<String>,
            wirelessAllowed: (String) -> Boolean,
            isAppleDevice: (BluetoothDevice) -> Boolean = { CarPlayCoexistence.isAppleBluetoothDevice(it) },
        ): WirelessConnectPlan {
            val nonAppleBonded = filterNonAppleDevices(bonded, isAppleDevice)
            val nonAppleConnected = filterNonAppleDevices(connected, isAppleDevice)
                .filter { wirelessAllowed(it.address) }
            val preferredMacs = rememberedMacs.filter { mac ->
                nonAppleBonded.any { it.address == mac } && wirelessAllowed(mac)
            }
            val preferredConnected = preferredMacs.mapNotNull { mac ->
                nonAppleConnected.firstOrNull { it.address == mac }
            }

            val target = when {
                preferredConnected.size == 1 -> preferredConnected[0]
                preferredConnected.isEmpty() && nonAppleConnected.size == 1 -> nonAppleConnected[0]
                preferredConnected.size > 1 -> preferredConnected[0]
                nonAppleConnected.size > 1 -> null
                // Per-device isConnected unavailable: fall back to a single preferred bonded MAC.
                preferredMacs.size == 1 -> nonAppleBonded.firstOrNull { it.address == preferredMacs.first() }
                else -> null
            }
            if (target != null) return WirelessConnectPlan.Direct(target)

            val choices = if (nonAppleConnected.isNotEmpty()) {
                nonAppleConnected
            } else {
                nonAppleBonded.filter { wirelessAllowed(it.address) }.sortedBy {
                    try { it.name } catch (_: SecurityException) { null } ?: it.address
                }
            }
            return if (choices.isEmpty()) WirelessConnectPlan.AllUsbOnly else WirelessConnectPlan.Choose(choices)
        }
    }
}

/** The update tile's line: the version to install when one is offered, else where things stand. */
internal fun updateText(context: android.content.Context, status: OtaController.Status): String {
    val version = BuildConfig.VERSION_NAME.removeSuffix("-debug").removeSuffix("-phone")
    if (status.state == OtaController.State.AVAILABLE) {
        return context.getString(R.string.da_update_install, status.latestVersion)
    }
    return when (status.state) {
        OtaController.State.CHECKING -> context.getString(R.string.da_update_hint_checking)
        OtaController.State.AVAILABLE -> context.getString(
            if (status.prerelease) R.string.da_update_hint_available_beta else R.string.da_update_hint_available)
        OtaController.State.UP_TO_DATE -> context.getString(
            if (status.allowBeta) R.string.da_update_hint_up_to_date_beta else R.string.da_update_hint_up_to_date,
            version)
        OtaController.State.FAILED -> context.getString(R.string.da_update_hint_failed, version)
        else -> context.getString(R.string.da_update_hint_current, version)
    }
}
