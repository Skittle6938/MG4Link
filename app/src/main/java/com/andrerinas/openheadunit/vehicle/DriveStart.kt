package com.andrerinas.openheadunit.vehicle

import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.saic.SaicClimate

/** The app's own drive starts, read from the car. */
object DriveStart : DriveStartTracker(RealCar)

/**
 * When the car was switched on, and its temperatures then, for [StartReserve]. Fed every second
 * while the car is on (whether or not Android Auto is connected); a gap longer than [GAP_MS] means
 * the car was off, and the next reading starts a new drive. The climate, its A/C and its setpoint
 * are read live for as long as the reserve lasts: switched on or off during the first 15 km or
 * 15 minutes, the reserve follows.
 *
 * The first reading can come before the car answers: when the app has just started (after an
 * update, or with the head unit), its link to the car's services is made a few seconds later. Read
 * once, the temperatures then stayed unknown for the whole drive and the reserve at
 * [StartReserve.BASE_WH] whatever the weather (seen on an SWI69 car, 2026-12-11). So what the car
 * has not given yet is asked again at each reading: the outside and pack temperatures for as long
 * as the reserve lasts ([RETRY_MS]), the cabin's during [CABIN_RETRY_MS] only, before the climate
 * has changed it. Apart from [DriveStart] so that tests can stand in for the car.
 */
open class DriveStartTracker(private val car: Car) {

    /** What is asked of the car; null when it does not answer. */
    interface Car {
        fun odometerKm(): Float?
        fun cabinC(): Float?
        fun outsideC(): Float?
        fun packC(): Float?
        fun setC(): Float?
        fun climateOn(): Boolean?
        fun acOn(): Boolean?
    }

    @Volatile private var startAtMs = 0L
    @Volatile private var lastSeenMs = 0L
    @Volatile private var startOdometerKm: Float? = null
    @Volatile var cabinC: Float? = null; private set
    @Volatile var outsideC: Float? = null; private set
    @Volatile var packC: Float? = null; private set
    @Volatile var setC: Float? = null; private set
    @Volatile var climateOn = false; private set
    /** The A/C itself; null while unreadable. */
    @Volatile var acOn: Boolean? = null; private set

    @Synchronized
    fun onReading(nowMs: Long) {
        if (startAtMs == 0L || nowMs - lastSeenMs > GAP_MS) {
            // A new drive keeps nothing of the one before: what the car does not give is missing.
            startOdometerKm = car.odometerKm()
            cabinC = cabin()
            outsideC = outside()
            packC = pack()
            setC = set()
            climateOn = car.climateOn() == true
            acOn = car.acOn()
            startAtMs = nowMs
        } else {
            val sinceStartMs = nowMs - startAtMs
            if (startOdometerKm == null) startOdometerKm = car.odometerKm()
            if (cabinC == null && sinceStartMs <= CABIN_RETRY_MS) cabinC = cabin()
            if (sinceStartMs <= RETRY_MS) {
                if (outsideC == null) outsideC = outside()
                if (packC == null) packC = pack()
            }
        }
        lastSeenMs = nowMs
    }

    /**
     * The reserve now; 0 before the first reading. [routeKm]: the guided route left, the final
     * destination's for Maps, the next stop's for MG4Link's own battery at arrival (#92).
     */
    fun reserveWh(nowMs: Long, routeKm: Float? = RouteLeft.km(nowMs)): Int {
        if (startAtMs == 0L) return 0
        // The climate as it is now, the temperatures as they were at the start.
        car.climateOn()?.let { climateOn = it }
        set()?.let { setC = it }
        car.acOn()?.let { acOn = it }
        val full = StartReserve.fullWh(climateOn, setC, cabinC, outsideC, packC, acOn)
        val odometer = car.odometerKm()
        val start = startOdometerKm
        val km = if (odometer != null && start != null) odometer - start else 0f
        val minutes = (nowMs - startAtMs) / 60_000f
        val remaining = StartReserve.remainingWh(full, km, minutes)
        return StartReserve.withinRouteWh(full, remaining, routeKm)
    }

    fun describe(): String =
        "climate=${if (climateOn) "on" else "off"} ac=${acOn?.let { if (it) "on" else "off" } ?: "-"} " +
            "set=${setC ?: "-"} cabin=${cabinC ?: "-"} outside=${outsideC ?: "-"} pack=${packC ?: "-"}"

    // A reading out of its range is as good as none, and asked again like one.
    private fun cabin(): Float? = car.cabinC()?.takeIf { it in -40f..80f }
    private fun outside(): Float? = car.outsideC()?.takeIf { it in -40f..60f }
    private fun pack(): Float? = car.packC()?.takeIf { it in -40f..80f }
    private fun set(): Float? = car.setC()?.takeIf { it in 10f..35f }

    companion object {
        /** Without a reading for longer than this, the car was off. */
        const val GAP_MS = 20 * 60_000L

        /** How long the cabin temperature is asked again: until the climate has changed it. */
        const val CABIN_RETRY_MS = 60_000L

        /** How long the outside and pack temperatures are asked again: as long as the reserve lasts. */
        val RETRY_MS = (StartReserve.FADE_MIN * 60_000f).toLong()
    }
}

/** The car itself; a read that throws is one the car did not answer. */
private object RealCar : DriveStartTracker.Car {
    override fun odometerKm(): Float? = read { EVHardware.getOdometerKm() }
    override fun cabinC(): Float? = read { EVHardware.getCabinTemperatureCelsius() }
    override fun outsideC(): Float? = read { SaicClimate.outsideTempCelsius() ?: EVHardware.getOutsideTempCelsius() }
    override fun packC(): Float? = read { EVHardware.getBatteryTemperatureCelsius() }
    override fun setC(): Float? = read { EVHardware.getTemperatureSetCelsius() }
    override fun climateOn(): Boolean? = read { SaicClimate.powerOn() }
    override fun acOn(): Boolean? = read { SaicClimate.acOn() }

    private inline fun <T> read(block: () -> T?): T? = runCatching(block).getOrNull()
}
