package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import kotlin.math.roundToInt

/**
 * The car's speed, gear and parking brake for the phone (#75), as car-built Android Auto head units
 * send them: Google Maps combines the speed with the phone's sensors to keep the position when GPS
 * is weak (tunnels, car parks) and to find the road again faster after a stop.
 *
 * Speed comes from the car's speed property (km/h). The gear is 1 P, 2 R, 3 N, 4 D on every SWI
 * firmware (measured on SWI69). The MG4 holds the parking brake on in P, so P stands for it too.
 *
 * The battery level and the car's own range go on the standard fuel sensor, the one Android Auto
 * apps other than Google Maps read through the Car App Library (CarInfo's EnergyLevel).
 */
object VehicleSensors {
    /** The last speed and gear read for the phone, for the position log line. */
    @Volatile var lastSent: String = "car data off"

    /** Raw gear value for P on every studied firmware. */
    const val RAW_PARK = 1

    /**
     * SpeedData field 1: metres per second × 1000 (speed_e3 in the Android Auto protocol). Once
     * named speed_e6 and sent as × 10^6, the phone read a speed 1000 times too high and Maps lost
     * the position (#75).
     */
    fun speedE3(kmh: Float): Int = (kmh.coerceIn(0f, 300f) / 3.6f * 1_000f).toInt()

    /** The Android Auto gear for a raw firmware value, or null when it is not a known gear. */
    fun gearFor(raw: Int?): Sensors.SensorBatch.GearData.GEAR? = when (raw) {
        RAW_PARK -> Sensors.SensorBatch.GearData.GEAR.PARK
        2 -> Sensors.SensorBatch.GearData.GEAR.REVERSE
        3 -> Sensors.SensorBatch.GearData.GEAR.NEUTRAL
        4 -> Sensors.SensorBatch.GearData.GEAR.DRIVE
        else -> null
    }

    /** One batch with what is known; null when there is nothing to send. */
    fun batch(speedKmh: Float?, gearRaw: Int?, sendSpeed: Boolean, sendGear: Boolean): Sensors.SensorBatch? {
        val builder = Sensors.SensorBatch.newBuilder()
        var any = false
        if (sendSpeed && speedKmh != null) {
            builder.addSpeedData(Sensors.SensorBatch.SpeedData.newBuilder().setSpeedE3(speedE3(speedKmh)))
            any = true
        }
        if (sendGear && gearRaw != null) {
            builder.addParkingbrakeData(Sensors.SensorBatch.ParkingBrakeData.newBuilder().setIsEngaged(gearRaw == RAW_PARK))
            gearFor(gearRaw)?.let { builder.addGearData(Sensors.SensorBatch.GearData.newBuilder().setGear(it)) }
            any = true
        }
        return if (any) builder.build() else null
    }

    /** What to send this tick: the speed while moving or when it changed, the gear when it changed. */
    data class Plan(val speed: Boolean, val gear: Boolean)

    fun plan(speedKmh: Float?, lastSpeedKmh: Float?, gearRaw: Int?, lastGearRaw: Int?): Plan = Plan(
        speed = speedKmh != null && (speedKmh > 0.5f || lastSpeedKmh == null || kotlin.math.abs(speedKmh - lastSpeedKmh) > 0.5f),
        gear = gearRaw != null && gearRaw != lastGearRaw,
    )

    fun message(batch: Sensors.SensorBatch) =
        AapMessage(Channel.ID_SEN, Sensors.SensorsMsgType.SENSOR_EVENT_VALUE, batch)

    /** The battery in per cent and the range the car shows, in kilometres. */
    data class Energy(val percent: Int, val rangeKm: Int)

    /** Sent again this often with nothing new, in case the phone missed one. */
    const val ENERGY_RESEND_MS = 30_000L

    /** What the fuel sensor takes from a battery reading; null when the reading is no figure. */
    fun energy(batteryPercent: Double, rangeKm: Int): Energy? =
        if (batteryPercent.isNaN()) null
        else Energy(batteryPercent.roundToInt().coerceIn(0, 100), rangeKm.coerceAtLeast(0))

    /** A new figure goes at once, the same one every [ENERGY_RESEND_MS]. */
    fun energyDue(energy: Energy, last: Energy?, sinceLastMs: Long): Boolean =
        energy != last || sinceLastMs >= ENERGY_RESEND_MS

    /**
     * FuelData as the Android Auto protocol has it: field 1 the level in per cent, field 2 the range
     * in kilometres. Those are the units of Google's receiver library, which the car's own Android
     * Auto is built on (fuelRemainingPercent and rangeKm, written to the wire as they are), and of
     * the Desktop Head Unit's `fuel` and `range` commands. Field 3, the low-fuel warning, is left
     * out: no signal read from the car says when it shows its own.
     */
    fun energyBatch(energy: Energy): Sensors.SensorBatch = Sensors.SensorBatch.newBuilder()
        .addFuelData(Sensors.SensorBatch.FuelData.newBuilder().setFuellevel(energy.percent).setRange(energy.rangeKm))
        .build()

    /** The odometer in tenths of a kilometre, as the protocol sends it; null when it is no figure. */
    fun odometerTenths(km: Double?): Int? =
        km?.takeIf { it.isFinite() && it >= 0 && it < Int.MAX_VALUE / 10.0 }?.let { (it * 10).roundToInt() }

    /** A new tenth of a kilometre goes at once, the same figure every [ENERGY_RESEND_MS]. */
    fun odometerDue(tenths: Int, last: Int?, sinceLastMs: Long): Boolean =
        tenths != last || sinceLastMs >= ENERGY_RESEND_MS

    /**
     * OdometerData: field 1 the total in tenths of a kilometre (kms_e1). Android Auto gives it to the
     * apps that read the car's mileage (CarInfo's Mileage, such as ABRP). The trip field is left out.
     */
    fun odometerBatch(tenths: Int): Sensors.SensorBatch = Sensors.SensorBatch.newBuilder()
        .addOdometerData(Sensors.SensorBatch.OdometerData.newBuilder().setKmsEl(tenths))
        .build()
}
