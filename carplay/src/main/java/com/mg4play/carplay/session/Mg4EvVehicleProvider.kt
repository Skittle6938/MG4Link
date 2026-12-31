package com.mg4play.carplay.session

import com.evsuite.hardware.EVHardware
import com.mg4play.carplay.protocol.transport.VehicleStatusProvider
import com.mg4play.carplay.protocol.transport.VehicleStatusSnapshot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Feeds live MG4 battery state of charge, remaining range, usable/max battery Wh, and charging
 * state from `:evhardware` into CarPlay's iAP2 `VehicleStatusUpdate` (`0xA101`) for Apple Maps
 * EV Routing.
 *
 * Returns `null` when no genuine battery reading is available (e.g., desk/phone testing or before
 * CarService binds), so iAP2 identification omits EV declaration rather than sending bogus values.
 */
class Mg4EvVehicleProvider(
    private val reader: () -> RawReading? = ::readFromEvHardware,
) : VehicleStatusProvider {

    data class RawReading(
        val socPercent: Float?,
        val remainingRangeKm: Int?,
        val energyKwh: Float?,
        val capacityKwh: Float?,
        val standardRangeKm: Float?,
        val chargePortConnected: Boolean?,
        val batteryPowerKw: Float?,
    )

    override fun snapshot(): VehicleStatusSnapshot? {
        val raw = runCatching { reader() }.getOrNull() ?: return null
        return buildSnapshot(raw)
    }

    companion object {
        private const val DEFAULT_MG4_CAPACITY_KWH = 61.7
        private const val DEFAULT_MG4_MAX_RANGE_KM = 435
        private const val LOW_SOC_WARNING_PERCENT = 15.0
        private const val LOW_RANGE_WARNING_KM = 40

        private fun readFromEvHardware(): RawReading = RawReading(
            socPercent = runCatching { EVHardware.getBatterySocPercent() }.getOrNull(),
            remainingRangeKm = runCatching { EVHardware.getRemainingRangeKm() }.getOrNull(),
            energyKwh = runCatching { EVHardware.getBatteryEnergyKwh() }.getOrNull(),
            capacityKwh = runCatching { EVHardware.getBatteryCapacityKwh() }.getOrNull(),
            standardRangeKm = runCatching { EVHardware.getStandardRangeKm() }.getOrNull(),
            chargePortConnected = runCatching { EVHardware.isChargePortConnected() }.getOrNull(),
            batteryPowerKw = runCatching { EVHardware.getBatteryPowerKw() }.getOrNull(),
        )

        internal fun buildSnapshot(raw: RawReading): VehicleStatusSnapshot? {
            val soc = raw.socPercent?.toDouble()?.takeIf { it.isFinite() && it in 0.0..100.0 }
                ?: return null

            val capacityKwh = raw.capacityKwh?.toDouble()
                ?.takeIf { it.isFinite() && it in 20.0..150.0 }
                ?: DEFAULT_MG4_CAPACITY_KWH
            val maxChargeWh = (capacityKwh * 1_000.0).roundToLong()

            val currentChargeWh = raw.energyKwh?.toDouble()
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= capacityKwh * 1.1 }
                ?.let { (it * 1_000.0).roundToLong() }
                ?: (maxChargeWh * soc / 100.0).roundToLong()

            // EVHardware.getStandardRangeKm() reads Android's PROP_RANGE_REMAINING (current range at
            // current SoC, not 100%-battery max range), so use it only as a fallback for rangeKm.
            val fallbackRemaining = raw.standardRangeKm?.toDouble()
                ?.takeIf { it.isFinite() && it in 0.0..1_200.0 }
                ?.roundToInt()
            val rangeKm = raw.remainingRangeKm?.takeIf { it in 0..1_200 }
                ?: fallbackRemaining
                ?: (DEFAULT_MG4_MAX_RANGE_KM * soc / 100.0).roundToInt()
            val maxRangeKm = if (soc >= 10.0 && rangeKm > 0) {
                (rangeKm * 100.0 / soc).roundToInt().coerceIn(150, 900)
            } else {
                DEFAULT_MG4_MAX_RANGE_KM
            }

            val charging = raw.chargePortConnected == true &&
                (raw.batteryPowerKw == null || raw.batteryPowerKw < -0.5f)
            val warning = soc <= LOW_SOC_WARNING_PERCENT || rangeKm in 1..LOW_RANGE_WARNING_KM

            return VehicleStatusSnapshot(
                rangeKm = rangeKm,
                rangeWarning = warning,
                batteryPercent = soc,
                currentChargeWh = currentChargeWh.coerceIn(0L, maxChargeWh),
                maxChargeWh = maxChargeWh,
                maxRangeKm = maxRangeKm,
                charging = charging,
            )
        }
    }
}
