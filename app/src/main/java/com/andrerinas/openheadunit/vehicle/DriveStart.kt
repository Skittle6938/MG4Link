package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.saic.SaicClimate
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/** The app's own drive starts, read from the car. */
object DriveStart : DriveStartTracker(RealCar, log = { AppLog.i("MG4Link drive start: $it") })

/**
 * When the car was switched on, its temperatures then and the share of the reserve that start
 * sets aside, for [StartReserve]. Fed every second once [Mg4EnergyProvider] reads the car: from
 * the app's start, or after a boot of the head unit from the first phone connection (the app is
 * then born before the profile unlocks), and from there on with or without Android Auto. The
 * climate, its A/C and its setpoint are read live for as long as the reserve lasts: switched on
 * or off during the first 15 km or 15 minutes, the reserve follows.
 *
 * Not seen for longer than [GAP_MS], the car is cold again: the next reading starts a new drive,
 * with the whole reserve and the temperatures of then. Seen again sooner, it is still partly at
 * temperature: the drive goes on with a new leg, which sets aside a share of the reserve only
 * ([StartReserve.shareAfterStop]: by how long the car was on in the last half hour, and by what
 * the stop can have cost), spent like the whole over 15 km or 15 minutes. A leg keeps the
 * temperatures of the drive's start: the car's own are no longer a cold car's.
 *
 * The first reading can come before the car answers: when the app has just started (after an
 * update, or with the head unit), its link to the car's services is made a few seconds later. Read
 * once, the temperatures then stayed unknown for the whole drive and the reserve at
 * [StartReserve.BASE_WH] whatever the weather (seen on an SWI69 car, 2026-12-11). So what the car
 * has not given yet is asked again at each reading: the outside and pack temperatures for as long
 * as the reserve lasts ([RETRY_MS]), the cabin's during [CABIN_RETRY_MS] of a drive's start only,
 * before the climate has changed it.
 *
 * A drive outlives the app: restarted on the road (an update, a crash, the head unit rebooting),
 * the app would otherwise take it for a new one and set a whole reserve aside again. What it takes
 * to go on is kept in a [Store] with the time the car was last seen, written when the car goes off
 * ([carGoingOff], so that the stop is timed from there) and every [SAVE_EVERY_MS] at most before
 * that: cut off without a word, the stop is known to that nearly. Seen again within [RESTART_MS]
 * of where the car may have run to, the leg goes on as if the app had never stopped; later, or
 * when the car said it was going off, it was a stop. Those times are the wall clock's, the only
 * one that outlives a reboot; when it went back, it says nothing about the stop and the drive is a
 * new one. A head unit can also boot with its clock not set: 2019-01-01 on an SWI69 car, set right
 * 27 s later, 3 s before the app starts but now and then after it (2 boots of 14 on 2026-12-11).
 * The first reading then waits for the clock, [CLOCK_WAIT_MS] at most, and nothing is written by a
 * clock that is not set.
 *
 * Nothing is written before the car has been seen for [SETTLE_MS]. A parked car's head unit boots
 * for a moment now and then: 21 times on 2026-12-10 on an SWI69 car, some 15 s each, often 4 in a
 * row in the minutes after a stop. No phone connected in those, so the car was not read; but read
 * then (a phone left plugged in), each would be a leg of a few seconds: nothing worth writing to
 * the flash, and nothing for the real start to go on with.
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

    /** False for a version that heats with a resistance: its cabin costs more to heat ([StartReserve.NO_HEAT_PUMP_FACTOR]). */
    @Volatile var heatPump = true

    /** Set once the app knows where; without it a drive lasts as long as the app does. */
    @Volatile var store: Store? = null

    /**
     * One time the car was switched on: when (time since boot, like the readings; before the boot
     * for a leg that a reboot interrupted), the share of the whole reserve set aside then, and the
     * odometer then. [cold]: the first of its drive, whose cabin is still a parked car's.
     */
    private data class Leg(val startMs: Long, val share: Float, val odometerKm: Float?, val cold: Boolean)

    @Volatile private var leg: Leg? = null
    private var lastSeenMs = 0L
    /** When the car was on before this leg, in the [GAP_MS] before it: each leg's start and end, oldest first. */
    private var earlier: List<Pair<Long, Long>> = emptyList()
    /** The odometer when the drive was last written: where the car stopped, when it does not say so after the stop. */
    private var writtenOdometerKm: Float? = null
    @Volatile var cabinC: Float? = null; private set
    @Volatile var outsideC: Float? = null; private set
    @Volatile var packC: Float? = null; private set
    @Volatile var setC: Float? = null; private set
    @Volatile var climateOn = false; private set
    /** The A/C itself; null while unreadable. */
    @Volatile var acOn: Boolean? = null; private set

    /** What was kept before this run of the app, from its first reading until that has placed it. */
    private var found: Kept? = null
    /** The first reading of this run of the app, for as long as it waits for the clock. */
    private var askedSinceMs: Long? = null
    /** The first reading since the car was last off, for this run of the app: nothing is written before [SETTLE_MS] from there. */
    private var seenSinceMs = 0L
    @Volatile private var goingOff = false
    /** The head unit said it was shutting down: what is written says so, until it proves to be still up. */
    private var saidOff = false
    private var unsaved = true
    private var savedAtMs = 0L

    @Synchronized
    fun onReading(nowMs: Long) {
        val firstReading = leg == null
        if (firstReading) {
            val askedSince = askedSinceMs ?: nowMs.also {
                askedSinceMs = it
                found = store?.load()?.let { text -> Kept.parse(text) }
            }
            // Only a clock that is set can tell how long ago what was kept is: it is given CLOCK_WAIT_MS to be.
            if (found != null && !clockSet() && nowMs - askedSince < CLOCK_WAIT_MS) return
            seenSinceMs = nowMs
        }
        val keptOff = firstReading && resume(nowMs)
        val was = leg
        val unseenMs = nowMs - lastSeenMs
        // Kept without a word of the car going off, a drive may have gone on for SAVE_EVERY_MS after it was written.
        val restartMs = if (firstReading && !keptOff) SAVE_EVERY_MS + RESTART_MS else RESTART_MS
        when {
            was == null -> newDrive(nowMs, unseenMs = null)
            unseenMs > GAP_MS -> newDrive(nowMs, unseenMs)
            keptOff || unseenMs > restartMs -> newLeg(nowMs, was, unseenMs)
            else -> goOn(nowMs, was, if (firstReading) unseenMs else null)
        }
        lastSeenMs = nowMs
        // Up for a moment only, the head unit leaves what was kept as it was.
        if (nowMs - seenSinceMs < SETTLE_MS) return
        val due = nowMs - savedAtMs >= SAVE_EVERY_MS
        if (goingOff) {
            goingOff = false
            saidOff = true
            unsaved = true
            log("the head unit shuts down: the drive is written with the car seen until now")
        } else if (due) {
            // Still up at the next periodic write: it did not shut down after all.
            saidOff = false
        }
        if (unsaved || due) save(nowMs)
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

    /** A cold car: nothing is left of the drive before, and what the car does not give is missing. */
    private fun newDrive(nowMs: Long, unseenMs: Long?) {
        log(if (unseenMs != null) "new drive, the car was last seen ${unseenMs / 60_000} min ago" else "new drive, none to go on with")
        val odometer = car.odometerKm()
        cabinC = cabin()
        outsideC = outside()
        packC = pack()
        setC = set()
        climateOn = car.climateOn() == true
        acOn = car.acOn()
        earlier = emptyList()
        writtenOdometerKm = null
        start(Leg(nowMs, 1f, odometer, cold = true))
    }

    /**
     * Switched on again [offMs] after it was last seen, within [GAP_MS]: the share of the reserve
     * this start sets aside, by what was left when the car went off and how long it was on lately.
     */
    private fun newLeg(nowMs: Long, was: Leg, offMs: Long) {
        val odometer = car.odometerKm()
        // The car did not move while it was off: where it is now is where it stopped.
        val stoppedAtKm = odometer ?: writtenOdometerKm
        val km = if (stoppedAtKm != null && was.odometerKm != null) stoppedAtKm - was.odometerKm else 0f
        val left = StartReserve.leftShare(was.share, km, (lastSeenMs - was.startMs) / 60_000f)
        val from = nowMs - GAP_MS
        earlier = (earlier + (was.startMs to lastSeenMs)).filter { it.second > from }.takeLast(MAX_EARLIER)
        val onMs = earlier.sumOf { (it.second - max(it.first, from)).coerceAtLeast(0L) }
        val share = StartReserve.shareAfterStop(left, offMs / 60_000f, onMs / 60_000f)
        log(
            "on again after ${offMs / 60_000} min off: ${percent(share)} % of the reserve " +
                "(${percent(left)} % left when it went off, on for ${onMs / 60_000} of the last ${GAP_MS / 60_000} min)",
        )
        start(Leg(nowMs, share, odometer, cold = false))
    }

    private fun start(new: Leg) {
        leg = new
        seenSinceMs = new.startMs
        // What the head unit said before the stop is not about this start.
        saidOff = false
        goingOff = false
        unsaved = true
    }

    /** The same leg, [unseenAtRestartMs] after the app last saw the car when it has just restarted. */
    private fun goOn(nowMs: Long, was: Leg, unseenAtRestartMs: Long?) {
        val sinceStartMs = nowMs - was.startMs
        if (unseenAtRestartMs != null) {
            log("the drive goes on: started ${sinceStartMs / 60_000} min ago, the car last seen ${unseenAtRestartMs / 1_000} s ago")
        }
        if (was.odometerKm == null) {
            car.odometerKm()?.let {
                leg = was.copy(odometerKm = it)
                unsaved = true
            }
        }
        if (was.cold && cabinC == null && sinceStartMs <= CABIN_RETRY_MS) cabinC = cabin()?.also { unsaved = true }
        if (sinceStartMs <= RETRY_MS) {
            if (outsideC == null) outsideC = outside()?.also { unsaved = true }
            if (packC == null) packC = pack()?.also { unsaved = true }
        }
    }

    /**
     * The reserve now; 0 before the first reading. [routeKm]: the guided route left, the final
     * destination's for Maps, the next stop's for MG4Link's own battery at arrival (#92).
     */
    fun reserveWh(nowMs: Long, routeKm: Float? = RouteLeft.km(nowMs)): Int {
        val now = leg ?: return 0
        // The climate as it is now, the temperatures as they were at the start.
        car.climateOn()?.let { climateOn = it }
        set()?.let { setC = it }
        car.acOn()?.let { acOn = it }
        val full = StartReserve.fullWh(climateOn, setC, cabinC, outsideC, packC, acOn, heatPump)
        val odometer = car.odometerKm()
        val km = if (odometer != null && now.odometerKm != null) odometer - now.odometerKm else 0f
        val minutes = (nowMs - now.startMs) / 60_000f
        val remaining = StartReserve.remainingWh(full, km, minutes, now.share)
        return StartReserve.withinRouteWh(full, remaining, routeKm)
    }

    /** What the reserve is worked out from; [share]: what the last start set aside of the whole. */
    fun describe(): String =
        "climate=${if (climateOn) "on" else "off"} ac=${acOn?.let { if (it) "on" else "off" } ?: "-"} " +
            "set=${setC ?: "-"} cabin=${cabinC ?: "-"} outside=${outsideC ?: "-"} pack=${packC ?: "-"} " +
            "share=${leg?.let { "${percent(it.share)}%" } ?: "-"}"

    private fun percent(share: Float) = (share * 100f).roundToInt()

    private fun clockSet() = wallClock() >= MIN_WALL_MS

    // A reading out of its range is as good as none, and asked again like one.
    private fun cabin(): Float? = car.cabinC()?.takeIf { it in CABIN_C }
    private fun outside(): Float? = car.outsideC()?.takeIf { it in OUTSIDE_C }
    private fun pack(): Float? = car.packC()?.takeIf { it in PACK_C }
    private fun set(): Float? = car.setC()?.takeIf { it in 10f..35f }

    /**
     * What was kept before this run of the app, placed in this run's time since boot: each moment
     * as long before the car was last seen as it was then. What becomes of it (the same leg, a new
     * one, a new drive) is for the caller, by how long ago that was. True when the car had said it
     * was going off.
     */
    private fun resume(nowMs: Long): Boolean {
        val kept = found ?: return false
        found = null
        if (!clockSet()) {
            log("the clock is not set: it cannot tell for how long the car was off")
            return false
        }
        val unseenMs = wallClock() - kept.seenWallMs
        if (unseenMs < -CLOCK_SLACK_MS) {
            log("the clock went back ${-unseenMs / 60_000} min since the car was last seen: it cannot tell for how long")
            return false
        }
        val seenMs = nowMs - unseenMs.coerceAtLeast(0L)
        fun placed(wallMs: Long) = seenMs - (kept.seenWallMs - wallMs)
        lastSeenMs = seenMs
        leg = Leg(placed(kept.startWallMs), kept.share, kept.odometerKm, cold = false)
        earlier = kept.earlier.map { placed(it.first) to placed(it.second) }
        writtenOdometerKm = kept.seenOdometerKm
        cabinC = kept.cabinC
        outsideC = kept.outsideC
        packC = kept.packC
        // The car is seen again: written as soon as that has lasted, not at the next periodic save.
        unsaved = true
        return kept.wentOff
    }

    private fun save(nowMs: Long) {
        val now = leg ?: return
        val to = store
        val wallNow = wallClock()
        // Written by a clock that is not set, the drive could not be placed afterwards: it waits for the clock.
        if (to != null && wallNow < MIN_WALL_MS) return
        car.odometerKm()?.let { writtenOdometerKm = it }
        savedAtMs = nowMs
        unsaved = false
        if (to == null) return
        // Each moment as the clock reads now: one that was set right meanwhile moves them all alike.
        fun wall(ms: Long) = wallNow - (nowMs - ms)
        val from = nowMs - GAP_MS
        val kept = Kept(
            wallNow, saidOff, wall(now.startMs), now.share, now.odometerKm, writtenOdometerKm, cabinC, outsideC, packC,
            earlier.filter { it.second > from }.map { wall(it.first) to wall(it.second) },
        )
        to.save(kept.format())
    }

    /**
     * A drive as it is kept: when the car was last seen and whether it then said it was going off;
     * the leg in progress (its start, its share of the reserve, the odometer at its start and when
     * written); what the drive's start read; when the car was on before this leg, oldest first.
     */
    internal data class Kept(
        val seenWallMs: Long,
        val wentOff: Boolean,
        val startWallMs: Long,
        val share: Float,
        val odometerKm: Float?,
        val seenOdometerKm: Float?,
        val cabinC: Float?,
        val outsideC: Float?,
        val packC: Float?,
        val earlier: List<Pair<Long, Long>> = emptyList(),
    ) {
        fun format(): String = buildString {
            append("$VERSION $seenWallMs ${if (wentOff) OFF else ON} $startWallMs $share")
            append(" ${odometerKm ?: NONE} ${seenOdometerKm ?: NONE} ${cabinC ?: NONE} ${outsideC ?: NONE} ${packC ?: NONE}")
            for ((from, to) in earlier) append(" $from$TO$to")
        }

        companion object {
            private const val VERSION = "2"
            private const val NONE = "-"
            private const val ON = "on"
            private const val OFF = "off"
            private const val TO = ":"

            /** The words before the earlier legs. */
            private const val FIXED = 10

            /** Null for anything but a text of [format]: a damaged file is no drive, never a wrong one. */
            fun parse(text: String): Kept? {
                val parts = text.trim().split(' ')
                if (parts.size !in FIXED..FIXED + MAX_EARLIER || parts[0] != VERSION) return null
                val seen = parts[1].toLongOrNull() ?: return null
                val wentOff = when (parts[2]) {
                    OFF -> true
                    ON -> false
                    else -> return null
                }
                val start = parts[3].toLongOrNull() ?: return null
                if (start > seen) return null
                val share = parts[4].toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null
                val read = parts.subList(5, FIXED).map { if (it == NONE) null else it.toFloatOrNull() ?: return null }
                // Each over before the next starts, the last before this leg does.
                var until = Long.MIN_VALUE
                val earlier = parts.drop(FIXED).map { part ->
                    val ends = part.split(TO)
                    if (ends.size != 2) return null
                    val from = ends[0].toLongOrNull() ?: return null
                    val to = ends[1].toLongOrNull() ?: return null
                    if (from < until || to < from) return null
                    until = to
                    from to to
                }
                if (until > start) return null
                return Kept(
                    seen, wentOff, start, share,
                    read[0]?.takeIf { it.isFinite() && it >= 0f },
                    read[1]?.takeIf { it.isFinite() && it >= 0f },
                    read[2]?.takeIf { it in CABIN_C },
                    read[3]?.takeIf { it in OUTSIDE_C },
                    read[4]?.takeIf { it in PACK_C },
                    earlier,
                )
            }
        }
    }

    companion object {
        /**
         * Not seen for longer than this, the car is cold again: a new drive, with the whole reserve
         * and the temperatures of then. Seen again sooner, it sets aside a share of it only.
         */
        val GAP_MS = (StartReserve.COLD_AGAIN_MIN * 60_000f).toLong()

        /**
         * How long the app or the head unit can take to come back on the road. Not seen for longer,
         * the car was off: the next reading starts a new leg, or a new drive after [GAP_MS].
         */
        const val RESTART_MS = 90_000L

        /** How long the cabin temperature is asked again: until the climate has changed it. */
        const val CABIN_RETRY_MS = 60_000L

        /** How long the outside and pack temperatures are asked again: as long as the reserve lasts. */
        val RETRY_MS = (StartReserve.FADE_MIN * 60_000f).toLong()

        /** The drive is written again this often at most: the storage is flash, and the stop need not be known closer. */
        const val SAVE_EVERY_MS = 2 * 60_000L

        /** How long the car must have been seen before anything is written: longer than a parked head unit stays up. */
        const val SETTLE_MS = 60_000L

        /** A clock this much behind the last time the car was seen was only set right; further back, it is not to be trusted. */
        const val CLOCK_SLACK_MS = 2 * 60_000L

        /** A clock before this (2026-01-01 UTC) is one the head unit has not set yet: this code is younger. */
        const val MIN_WALL_MS = 1_767_225_600_000L

        /** How long the first reading waits for the clock to be set, when a drive was kept to go on with. */
        const val CLOCK_WAIT_MS = 20_000L

        /** How many legs are kept from the half hour before the one in progress; of more, the oldest are forgotten. */
        const val MAX_EARLIER = 8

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
