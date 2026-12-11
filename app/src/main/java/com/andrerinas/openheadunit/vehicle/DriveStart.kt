package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.saic.SaicClimate
import java.io.File

/** The app's own drive starts, read from the car. */
object DriveStart : DriveStartTracker(RealCar, log = { AppLog.i("MG4Link drive start: $it") })

/**
 * When the car was switched on, and its temperatures then, for [StartReserve]. Fed every second
 * once [Mg4EnergyProvider] reads the car: from the app's start, or after a boot of the head unit
 * from the first phone connection (the app is then born before the profile unlocks), and from
 * there on with or without Android Auto. A gap longer than [GAP_MS] means the car was off, and the
 * next reading starts a new drive. The climate, its A/C and its setpoint are read live for as long
 * as the reserve lasts: switched on or off during the first 15 km or 15 minutes, the reserve
 * follows.
 *
 * The first reading can come before the car answers: when the app has just started (after an
 * update, or with the head unit), its link to the car's services is made a few seconds later. Read
 * once, the temperatures then stayed unknown for the whole drive and the reserve at
 * [StartReserve.BASE_WH] whatever the weather (seen on an SWI69 car, 2026-12-11). So what the car
 * has not given yet is asked again at each reading: the outside and pack temperatures for as long
 * as the reserve lasts ([RETRY_MS]), the cabin's during [CABIN_RETRY_MS] only, before the climate
 * has changed it.
 *
 * A drive outlives the app: restarted on the road (an update, a crash, the head unit rebooting),
 * or started again after a short stop, the app would otherwise take it for a new one and set a
 * whole reserve aside again. What it takes to go on is kept in a [Store] with the time the car was
 * last seen, written when the car goes off ([carGoingOff], so that the stop is timed from there)
 * and every [SAVE_EVERY_MS] at most before that: cut off without a word, the stop is known to that
 * nearly. Those times are the wall clock's, the only one that outlives a reboot; when it went back,
 * it says nothing about the stop and the drive is a new one.
 *
 * Nothing is written before the car has been seen for [SETTLE_MS]. A parked car's head unit boots
 * for a moment now and then: 21 times on 2026-12-10 on an SWI69 car, some 15 s each, often 4 in a
 * row in the minutes after a stop. No phone connected in those, so the car was not read; but read
 * then (a phone left plugged in), it would be taken for seen: the stop would look shorter, or a
 * drive would start that the real start then goes on with, its reserve spent.
 *
 * Apart from [DriveStart] so that tests can stand in for the car, the clock and the storage.
 */
open class DriveStartTracker(
    private val car: Car,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {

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

    /** Where a drive is kept while the app is not running: one short text, given back as it was. */
    interface Store {
        fun load(): String?
        fun save(text: String)
    }

    /** Set once the app knows where; without it a drive lasts as long as the app does. */
    @Volatile var store: Store? = null

    @Volatile private var started = false
    /** Time since boot, like the readings; before the boot for a drive that a reboot interrupted. */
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

    /** This run's first reading: nothing is written before [SETTLE_MS] from there. */
    private var seenSinceMs = 0L
    @Volatile private var goingOff = false
    private var unsaved = true
    private var savedAtMs = 0L

    @Synchronized
    fun onReading(nowMs: Long) {
        val firstReading = !started
        if (firstReading) {
            seenSinceMs = nowMs
            resume(nowMs)
        }
        val unseenMs = nowMs - lastSeenMs
        if (!started || unseenMs > GAP_MS) {
            log(if (started) "new drive, the car was last seen ${unseenMs / 60_000} min ago" else "new drive, none to go on with")
            // A new drive keeps nothing of the one before: what the car does not give is missing.
            startOdometerKm = car.odometerKm()
            cabinC = cabin()
            outsideC = outside()
            packC = pack()
            setC = set()
            climateOn = car.climateOn() == true
            acOn = car.acOn()
            startAtMs = nowMs
            started = true
            unsaved = true
        } else {
            val sinceStartMs = nowMs - startAtMs
            if (firstReading) {
                log("the drive goes on: started ${sinceStartMs / 60_000} min ago, the car last seen ${unseenMs / 1_000} s ago")
            }
            if (startOdometerKm == null) startOdometerKm = car.odometerKm()?.also { unsaved = true }
            if (cabinC == null && sinceStartMs <= CABIN_RETRY_MS) cabinC = cabin()?.also { unsaved = true }
            if (sinceStartMs <= RETRY_MS) {
                if (outsideC == null) outsideC = outside()?.also { unsaved = true }
                if (packC == null) packC = pack()?.also { unsaved = true }
            }
        }
        lastSeenMs = nowMs
        // Up for a moment only, the head unit leaves what was kept as it was.
        if (nowMs - seenSinceMs < SETTLE_MS) return
        if (goingOff) {
            goingOff = false
            unsaved = true
            log("the head unit shuts down: the drive is written with the car seen until now")
        }
        if (unsaved || nowMs - savedAtMs >= SAVE_EVERY_MS) save(nowMs)
    }

    /**
     * The head unit shuts down with the car: the drive is written again at the next reading, within
     * a second, so that the stop counts from here and not from the last periodic write. On an SWI69
     * car the shutdown signal ended each of the 8 drives in its logs, 6 to 12 s before the app's last
     * line (2026-12-09 to 11). Cut off without it, the periodic write stands.
     */
    fun carGoingOff() {
        goingOff = true
    }

    /**
     * The reserve now; 0 before the first reading. [routeKm]: the guided route left, the final
     * destination's for Maps, the next stop's for MG4Link's own battery at arrival (#92).
     */
    fun reserveWh(nowMs: Long, routeKm: Float? = RouteLeft.km(nowMs)): Int {
        if (!started) return 0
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
    private fun cabin(): Float? = car.cabinC()?.takeIf { it in CABIN_C }
    private fun outside(): Float? = car.outsideC()?.takeIf { it in OUTSIDE_C }
    private fun pack(): Float? = car.packC()?.takeIf { it in PACK_C }
    private fun set(): Float? = car.setC()?.takeIf { it in 10f..35f }

    /**
     * The drive kept before this run of the app, placed in this run's time since boot: its start
     * as long before the car was last seen as it was then. Whether it goes on is for the caller,
     * by the same gap as between two readings.
     */
    private fun resume(nowMs: Long) {
        val kept = store?.load()?.let { Kept.parse(it) } ?: return
        val unseenMs = wallClock() - kept.seenWallMs
        if (unseenMs < -CLOCK_SLACK_MS) {
            log("the clock went back ${-unseenMs / 60_000} min since the car was last seen: it cannot tell for how long")
            return
        }
        lastSeenMs = nowMs - unseenMs.coerceAtLeast(0L)
        startAtMs = lastSeenMs - (kept.seenWallMs - kept.startWallMs)
        startOdometerKm = kept.odometerKm
        cabinC = kept.cabinC
        outsideC = kept.outsideC
        packC = kept.packC
        started = true
        // The car is seen again: written as soon as that has lasted, not at the next periodic save.
        unsaved = true
    }

    private fun save(nowMs: Long) {
        val to = store ?: return
        val wallNow = wallClock()
        // The start as the clock reads now: one that was set right meanwhile moves both times alike.
        to.save(Kept(wallNow, wallNow - (nowMs - startAtMs), startOdometerKm, cabinC, outsideC, packC).format())
        savedAtMs = nowMs
        unsaved = false
    }

    /** A drive as it is kept: when the car was last seen and when it started, and what it read then. */
    internal data class Kept(
        val seenWallMs: Long,
        val startWallMs: Long,
        val odometerKm: Float?,
        val cabinC: Float?,
        val outsideC: Float?,
        val packC: Float?,
    ) {
        fun format(): String =
            "$VERSION $seenWallMs $startWallMs ${odometerKm ?: NONE} ${cabinC ?: NONE} ${outsideC ?: NONE} ${packC ?: NONE}"

        companion object {
            private const val VERSION = "1"
            private const val NONE = "-"

            /** Null for anything but a text of [format]: a damaged file is no drive, never a wrong one. */
            fun parse(text: String): Kept? {
                val parts = text.trim().split(' ')
                if (parts.size != 7 || parts[0] != VERSION) return null
                val seen = parts[1].toLongOrNull() ?: return null
                val start = parts[2].toLongOrNull() ?: return null
                if (start > seen) return null
                val read = parts.drop(3).map { if (it == NONE) null else it.toFloatOrNull() ?: return null }
                return Kept(
                    seen, start,
                    read[0]?.takeIf { it.isFinite() && it >= 0f },
                    read[1]?.takeIf { it in CABIN_C },
                    read[2]?.takeIf { it in OUTSIDE_C },
                    read[3]?.takeIf { it in PACK_C },
                )
            }
        }
    }

    companion object {
        /**
         * Without a reading for longer than this, the car was off; a shorter stop is the same drive
         * and sets nothing new aside. Half an hour since 2026-12-11, 20 minutes before.
         */
        const val GAP_MS = 30 * 60_000L

        /** How long the cabin temperature is asked again: until the climate has changed it. */
        const val CABIN_RETRY_MS = 60_000L

        /** How long the outside and pack temperatures are asked again: as long as the reserve lasts. */
        val RETRY_MS = (StartReserve.FADE_MIN * 60_000f).toLong()

        /** The drive is written again this often at most: the storage is flash, and the stop need not be known closer. */
        const val SAVE_EVERY_MS = 2 * 60_000L

        /** How long a run of the app must have seen the car before it writes anything: longer than a parked head unit stays up. */
        const val SETTLE_MS = 60_000L

        /** A clock this much behind the last time the car was seen was only set right; further back, it is not to be trusted. */
        const val CLOCK_SLACK_MS = 2 * 60_000L

        private val CABIN_C = -40f..80f
        private val OUTSIDE_C = -40f..60f
        private val PACK_C = -40f..80f
    }
}

/** A drive kept in one small file; a failure there only costs the memory of the drive. */
class DriveStartFile(private val file: File) : DriveStartTracker.Store {
    override fun load(): String? = runCatching { if (file.isFile) file.readText() else null }.getOrNull()

    override fun save(text: String) {
        runCatching { file.writeText(text) }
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
