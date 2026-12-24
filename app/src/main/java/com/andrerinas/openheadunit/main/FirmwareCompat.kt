package com.andrerinas.openheadunit.main

import android.content.Context
import com.andrerinas.openheadunit.R

/**
 * Car firmwares known not to run wireless Android Auto: their Bluetooth stack allows one app
 * connection at a time, so the phone never opens the Android Auto one (seen on SWI68 R46, fixed
 * in R63, on SWI69 R21, fixed in R45, on SWI131 R05, on SWI132 R29, fixed in R43, and on SWI165 R11, #26). Shown on the home screen for those who install without the README.
 */
object FirmwareCompat {
    private val version = Regex("""^(SWI\d+)-\d+-\d+R(\d+)""")

    /** The firmwares on which the phone never opens the Android Auto Bluetooth connection. */
    private val NO_WIRELESS = setOf("SWI68 46", "SWI69 21", "SWI131 5", "SWI132 29", "SWI165 11")

    /** Whether wireless Android Auto can work on [firmware] (ro.build.mt2712.version). */
    fun wirelessWorks(firmware: String): Boolean {
        val m = version.find(firmware.trim()) ?: return true
        return "${m.groupValues[1]} ${m.groupValues[2].toInt()}" !in NO_WIRELESS
    }

    /**
     * Whether wireless Android Auto can work on this car: not on the firmwares above, nor with an
     * external Bluetooth module.
     */
    fun wirelessPossible(context: Context): Boolean {
        if (!wirelessWorks(com.evsuite.hardware.FirmwareInfo.getDetectedString())) return false
        return com.andrerinas.openheadunit.utils.BluetoothHelper.externalBtEvidence == null
    }

    /** The warning for [firmware] (ro.build.mt2712.version), or null when it is not a known bad one. */
    fun warning(context: Context, firmware: String): String? {
        val m = version.find(firmware.trim()) ?: return null
        val name = "${m.groupValues[1]} R${m.groupValues[2]}"
        return when ("${m.groupValues[1]} ${m.groupValues[2].toInt()}") {
            "SWI68 46" -> context.getString(R.string.da_firmware_hotspot_update, name, "SWI68 R63")
            "SWI69 21" -> context.getString(R.string.da_firmware_hotspot_update, name, "SWI69 R45")
            "SWI132 29" -> context.getString(R.string.da_firmware_hotspot_update, name, "SWI132 R43")
            "SWI131 5", "SWI165 11" -> context.getString(R.string.da_firmware_hotspot_no_update, name)
            else -> null
        }
    }

    /** First-start welcome text for firmwares whose Bluetooth blocks car-hotspot wireless AA. */
    fun tutorialWelcome(context: Context, firmware: String): String? {
        val m = version.find(firmware.trim()) ?: return null
        val name = "${m.groupValues[1]} R${m.groupValues[2]}"
        return when ("${m.groupValues[1]} ${m.groupValues[2].toInt()}") {
            "SWI68 46" -> context.getString(R.string.tuto_welcome_hotspot_update, name, "SWI68 R63")
            "SWI69 21" -> context.getString(R.string.tuto_welcome_hotspot_update, name, "SWI69 R45")
            "SWI132 29" -> context.getString(R.string.tuto_welcome_hotspot_update, name, "SWI132 R43")
            "SWI131 5", "SWI165 11" -> context.getString(R.string.tuto_welcome_hotspot_no_update, name)
            else -> null
        }
    }
}
