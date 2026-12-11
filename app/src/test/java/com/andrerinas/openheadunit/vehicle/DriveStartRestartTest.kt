package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.longIn
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.math.max
import kotlin.math.min

/**
 * A drive across what interrupts the app: restarted on the road, the head unit rebooting, the car
 * switched off for a while. Each was a new start for an app that only had its memory, and since
 * the temperatures are asked again (DriveStartTest) a whole reserve would be set aside again in a
 * warm car. The drive is kept with the time the car was last seen, to within two minutes, once
 * the car has been seen for a minute: a parked car's head unit that boots for a few seconds keeps
 * nothing.
 *
 * Restarted on the road, the app goes on as if it had not stopped. After a stop, the car sets
 * aside a share of the reserve by how long it was on in the last half hour: nothing out of 30
 * minutes of driving, half after 15, five sixths after a 5 minute trip (#14, 2026-12-11).
 */
class DriveStartRestartTest {

    /** What the app keeps the drive in, here in memory; counts how often it is written. */
    private class Memory(var text: String? = null) : DriveStartTracker.Store {
        var saves = 0
        override fun load() = text
        override fun save(text: String) {
            this.text = text
            saves++
        }
    }

    /** Time as it passes, and as the head unit has it: its clock, and the time since it booted. */
    private class World {
        var trueMs = 0L
        /** What the head unit's clock is ahead by; negative when behind. */
        var clockAheadMs = 0L
        /** False for a head unit that has just booted: its clock still counts from 2019-01-01. */
        var clockSet = true
        private var bootAtMs = -BOOTED_BEFORE_MS

        val wallMs get() = if (clockSet) WALL_AT_START_MS + trueMs + clockAheadMs else WALL_AT_BOOT_MS + sinceBootMs
        val sinceBootMs get() = trueMs - bootAtMs
        /** What a head unit that never reboots stamps its readings with. */
        val sinceFirstBootMs get() = trueMs + BOOTED_BEFORE_MS

        /** The head unit is back up: now is its first reading, [BOOT_TAKES_MS] after it booted. */
        fun reboot() {
            bootAtMs = trueMs - BOOT_TAKES_MS
        }
    }

    private val car = FakeStartCar()
    private val world = World()
    private val kept = Memory()
    private val logs = mutableListOf<String>()

    /** The app starting: nothing of its last run but what was kept. */
    private fun app() = DriveStartTracker(car, wallClock = { world.wallMs }, log = { logs += it }).also { it.store = kept }

    private fun DriveStartTracker.reads() = onReading(world.sinceBootMs)

    /** [seconds] more of readings, one per second. */
    private fun DriveStartTracker.runs(seconds: Int) = repeat(seconds) {
        world.trueMs += 1_000
        reads()
    }

    /** [seconds] more, at the last of which the head unit says it shuts down with the car. */
    private fun DriveStartTracker.runsAndGoesOff(seconds: Int) {
        runs(seconds - 1)
        carGoingOff()
        runs(1)
    }

    private fun DriveStartTracker.reserve() = reserveWh(world.sinceBootMs, routeKm = null)

    /** A drive at 5 °C with the heating on (1500 Wh set aside), [minutes] long so far. */
    private fun coldDrive(minutes: Int): DriveStartTracker {
        car.outside = 5f; car.climate = true; car.odometer = 30_000f
        return app().apply { reads(); runs(minutes * 60) }
    }

    /** The same drive, to the car switched off after [minutes] in town: the odometer hardly moved. */
    private fun coldTrip(minutes: Int): DriveStartTracker {
        car.outside = 5f; car.climate = true; car.odometer = 30_000f
        return app().apply { reads(); runsAndGoesOff(minutes * 60) }
    }

    /** The car switched on again [minutes] later: the head unit boots, and the app reads the car. */
    private fun startsAgainAfter(minutes: Int): DriveStartTracker {
        world.trueMs += minutes * 60_000L
        world.reboot()
        return app().apply { reads() }
    }

    // Restarted on the road

    @Test
    fun `the app restarted on the road goes on with the drive`() {
        val before = coldDrive(minutes = 5)
        car.odometer = 30_007.5f

        // An update or a crash: 20 s without a reading, then the app again with nothing in memory.
        world.trueMs += 20_000
        car.outside = 9f
        val after = app().apply { reads() }

        assertEquals(5f, after.outsideC)
        // Half of the 15 km are done since the start: half is left, as for the app that never stopped.
        assertEquals(750, after.reserve())
        assertEquals(before.reserve(), after.reserve())
        assertEquals("the drive goes on: started 5 min ago, the car last seen 20 s ago", logs.last())
    }

    @Test
    fun `the head unit rebooting on the road goes on with the drive`() {
        coldDrive(minutes = 5)

        // A minute to come back up, and the time since boot starts again.
        world.trueMs += 60_000
        world.reboot()
        val after = app().apply { reads() }

        assertEquals(5f, after.outsideC)
        // 6 of the 15 minutes are gone: 900 of the 1500 Wh are left, then 800 a minute later.
        assertEquals(900, after.reserve())
        after.runs(60)
        assertEquals(800, after.reserve())
    }

    @Test
    fun `without a word of the car going off, 3 minutes may be the app coming back - the drive goes on`() {
        coldDrive(minutes = 5)

        world.trueMs += 3 * 60_000L
        val after = app().apply { reads() }

        // 8 of the 15 minutes are gone.
        assertEquals(700, after.reserve())
        assertEquals("the drive goes on: started 8 min ago, the car last seen 180 s ago", logs.last())
    }

    @Test
    fun `without a word, 4 minutes are more than the app takes to come back - the car was off`() {
        coldDrive(minutes = 5)

        world.trueMs += 4 * 60_000L
        val after = app().apply { reads() }

        // Two thirds were left, and 4 minutes off give 4/30 back.
        assertEquals(1200, after.reserve())
        assertEquals("on again after 4 min off: 80 % of the reserve (67 % left when it went off, on for 5 of the last 30 min)", logs.last())
    }

    @Test
    fun `said to be going off, 3 minutes are a stop`() {
        coldTrip(minutes = 5)

        world.trueMs += 3 * 60_000L
        val after = app().apply { reads() }

        // Two thirds were left, and 3 minutes off give a tenth back.
        assertEquals(1150, after.reserve())
        assertEquals("on again after 3 min off: 77 % of the reserve (67 % left when it went off, on for 5 of the last 30 min)", logs.last())
    }

    // Switched on again within half an hour

    @Test
    fun `out of 30 minutes of driving, next to nothing is set aside again`() {
        coldTrip(minutes = 30)

        val after = startsAgainAfter(minutes = 1)

        // The minute off is all there is: a thirtieth of the 1500 Wh.
        assertEquals(50, after.reserve())
        assertEquals("on again after 1 min off: 3 % of the reserve (0 % left when it went off, on for 29 of the last 30 min)", logs.last())
    }

    @Test
    fun `15 minutes of driving a quarter of an hour ago set half of the reserve aside`() {
        coldTrip(minutes = 15)

        car.outside = 4f
        val after = startsAgainAfter(minutes = 15)

        assertEquals(750, after.reserve())
        assertEquals("on again after 15 min off: 50 % of the reserve (0 % left when it went off, on for 15 of the last 30 min)", logs.last())
        // The temperatures stay the drive's: the car's own are no longer a cold car's.
        assertEquals(5f, after.outsideC)
    }

    @Test
    fun `a 5 minute trip a quarter of an hour ago still sets five sixths of it aside`() {
        coldTrip(minutes = 5)

        val after = startsAgainAfter(minutes = 15)

        assertEquals(1250, after.reserve())
        assertEquals("on again after 15 min off: 83 % of the reserve (67 % left when it went off, on for 5 of the last 30 min)", logs.last())
    }

    @Test
    fun `a stop gives back no more than its length - 3 minutes after 15 of driving, a tenth`() {
        coldTrip(minutes = 15)

        val after = startsAgainAfter(minutes = 3)

        // Not the half that 15 minutes on in the last 30 would allow: the reserve was spent, and the car has hardly cooled.
        assertEquals(150, after.reserve())
        assertEquals("on again after 3 min off: 10 % of the reserve (0 % left when it went off, on for 15 of the last 30 min)", logs.last())
    }

    @Test
    fun `what the car did more than half an hour ago no longer counts`() {
        coldTrip(minutes = 20)

        val after = startsAgainAfter(minutes = 20)

        // On for 10 of the last 30 minutes only: two thirds.
        assertEquals(1000, after.reserve())
        assertEquals("on again after 20 min off: 67 % of the reserve (0 % left when it went off, on for 10 of the last 30 min)", logs.last())
    }

    @Test
    fun `two short trips in the half hour count together`() {
        coldTrip(minutes = 5)

        val second = startsAgainAfter(minutes = 5)
        // On for 5 of the last 10 minutes: five sixths, which is also what was left plus the 5 minutes off.
        assertEquals(1250, second.reserve())
        second.runsAndGoesOff(5 * 60)

        val third = startsAgainAfter(minutes = 10)
        // Half was left and the stop would bring it to five sixths, but the car was on for 10 of the last 30 minutes.
        assertEquals(1000, third.reserve())
        assertEquals("on again after 10 min off: 67 % of the reserve (50 % left when it went off, on for 10 of the last 30 min)", logs.last())
    }

    @Test
    fun `the share set aside is spent like the whole, over 15 km or 15 minutes`() {
        coldTrip(minutes = 15)
        val after = startsAgainAfter(minutes = 15)
        assertEquals(750, after.reserve())

        // 3 of the 15 minutes: a fifth of the whole reserve off the half.
        after.runs(3 * 60)
        assertEquals(450, after.reserve())
        // 6 of the 15 km since this start: two fifths off the half.
        car.odometer = 30_006f
        assertEquals(150, after.reserve())
        car.odometer = 30_007.5f
        assertEquals(0, after.reserve())
    }

    @Test
    fun `off for half an hour to the second, the whole reserve at the drive's temperatures - a second more, a new drive`() {
        coldTrip(minutes = 10)

        car.outside = 6f
        val sameDrive = startsAgainAfter(minutes = 30)
        assertEquals(5f, sameDrive.outsideC)
        assertEquals(1500, sameDrive.reserve())
        assertEquals("on again after 30 min off: 100 % of the reserve (33 % left when it went off, on for 0 of the last 30 min)", logs.last())

        // Up for a moment only, it wrote nothing: a second later the app finds the same drive.
        world.trueMs += 1_000
        val newDrive = app().apply { reads() }
        assertEquals(6f, newDrive.outsideC)
        // 300 Wh + 75 Wh for each of the 15 degrees to 21 °C.
        assertEquals(1425, newDrive.reserve())
        assertEquals("new drive, the car was last seen 30 min ago", logs.last())
    }

    @Test
    fun `cut off without a word, the stop counts from the last write and more is set aside`() {
        coldDrive(minutes = 11).apply { runs(90) }

        // Last written a minute and a half before: 11 minutes of driving are known, not 12 and a half,
        // and the 10 minutes off count as 11 and a half.
        world.trueMs += 10 * 60_000L
        world.reboot()
        val after = app().apply { reads() }

        // Said to be going off, it would be 750 Wh: a sixth left, and a third back from the stop.
        assertEquals(950, after.reserve())
        assertEquals("on again after 11 min off: 63 % of the reserve (27 % left when it went off, on for 11 of the last 30 min)", logs.last())
    }

    @Test
    fun `after 45 minutes off it is a new drive, with the temperatures of now`() {
        coldDrive(minutes = 10)

        world.trueMs += 45 * 60_000L
        world.reboot()
        car.outside = 6f
        val after = app().apply { reads() }

        assertEquals(6f, after.outsideC)
        // 300 Wh + 75 Wh for each of the 15 degrees to 21 °C.
        assertEquals(1425, after.reserve())
        // Last written a minute before the stop.
        assertEquals("new drive, the car was last seen 46 min ago", logs.last())
    }

    @Test
    fun `a car silent after the stop - the odometer written when it went off tells how far it drove`() {
        car.outside = 5f; car.climate = true; car.odometer = 30_000f
        val trip = app().apply { reads(); runs(10 * 60 - 1) }
        // 20 km of fast road in 10 minutes: the reserve is spent well before the 15 minutes.
        car.odometer = 30_020f
        trip.carGoingOff()
        trip.runs(1)

        car.odometer = null
        val after = startsAgainAfter(minutes = 10)
        // Nothing was left and 10 minutes off give a third back; by the minutes alone it would be two thirds.
        assertEquals(500, after.reserve())

        // The odometer answers: the km of this start count from there.
        car.odometer = 30_020f
        after.runs(1)
        car.odometer = 30_023f
        assertEquals(200, after.reserve())
    }

    // The app's own starts

    @Test
    fun `restarted before the car answered, the app still asks`() {
        val before = app().apply { reads(); runs(70) }
        assertNull(before.outsideC)

        world.trueMs += 3_000
        val after = app().apply { reads() }
        assertNull(after.outsideC)
        car.outside = 5f; car.climate = true
        after.runs(1)
        assertEquals(5f, after.outsideC)
        // 74 s of the 15 min are gone since the start, which the restart did not move.
        assertEquals(1377, after.reserve())
    }

    @Test
    fun `restarted in its first minute, the app starts the drive again and still asks`() {
        app().apply { reads(); runs(5) }
        assertEquals(0, kept.saves)

        world.trueMs += 3_000
        val after = app().apply { reads() }
        assertEquals("new drive, none to go on with", logs.last())
        assertNull(after.outsideC)
        car.outside = 5f; car.climate = true
        after.runs(1)
        assertEquals(5f, after.outsideC)
        // The start moved by the 8 s before the restart: nothing next to the 15 minutes.
        assertEquals(1498, after.reserve())
    }

    @Test
    fun `a head unit up for a moment while the car is parked leaves the kept drive as it was`() {
        coldTrip(minutes = 10)
        val asLeft = kept.text
        val writes = kept.saves

        // 40 minutes later it boots, reads the car for 13 s and shuts down, as it does now and then.
        world.trueMs += 40 * 60_000L
        world.reboot()
        app().apply { reads(); runs(2); carGoingOff(); runs(11) }
        assertEquals(asLeft, kept.text)
        assertEquals(writes, kept.saves)

        // The real start 10 minutes after that is a new drive, with its whole reserve.
        world.trueMs += 10 * 60_000L
        world.reboot()
        car.outside = 6f
        val after = app().apply { reads() }
        assertEquals(6f, after.outsideC)
        assertEquals(1425, after.reserve())
        assertEquals("new drive, the car was last seen 50 min ago", logs.last())
    }

    @Test
    fun `such moments after a stop change nothing to what the next start sets aside`() {
        coldTrip(minutes = 10)
        val asLeft = kept.text

        // Four of them in the nine minutes after the stop, as on an SWI69 car.
        val momentMs = 2 * 60_000L + 13_000L
        repeat(4) {
            world.trueMs += 2 * 60_000L
            world.reboot()
            app().apply { reads(); runs(2); carGoingOff(); runs(11) }
        }
        assertEquals(asLeft, kept.text)

        // 20 minutes after the stop: on for 10 of the last 30 minutes, as if they had not been.
        world.trueMs += 20 * 60_000L - 4 * momentMs
        world.reboot()
        val after = app().apply { reads() }
        assertEquals(1000, after.reserve())
        assertEquals("on again after 20 min off: 67 % of the reserve (33 % left when it went off, on for 10 of the last 30 min)", logs.last())
    }

    @Test
    fun `a head unit that sleeps with the car and wakes for a moment writes nothing either`() {
        val drive = coldDrive(minutes = 5)
        val asLeft = kept.text
        val writes = kept.saves

        // Asleep for 10 minutes, then awake for 13 s during which it says it shuts down: the app is still in memory.
        world.trueMs += 10 * 60_000L
        drive.apply { reads(); runs(2); carGoingOff(); runs(11) }
        assertEquals(asLeft, kept.text)
        assertEquals(writes, kept.saves)

        // Awake for good 10 minutes later: written once that has lasted a minute, and not as a car going off.
        world.trueMs += 10 * 60_000L
        drive.apply { reads(); runs(59) }
        assertEquals(writes, kept.saves)
        drive.runs(1)
        assertEquals(writes + 1, kept.saves)
        assertEquals(false, DriveStartTracker.Kept.parse(kept.text!!)!!.wentOff)
    }

    // The clock

    @Test
    fun `a clock that went back cannot tell how long the car was off - a new drive`() {
        coldDrive(minutes = 5)

        world.trueMs += 20_000
        world.clockAheadMs = -10 * 60_000L
        car.outside = 6f
        val after = app().apply { reads() }

        assertEquals(6f, after.outsideC)
        assertEquals(1425, after.reserve())
        assertEquals("new drive, none to go on with", logs.last())
        assertTrue(logs.any { it.startsWith("the clock went back 9 min") })
    }

    @Test
    fun `a clock a minute behind was only set right - the drive goes on`() {
        coldDrive(minutes = 5)

        // Last written 5 min after the start; 20 s later the clock reads 70 s before that.
        world.trueMs += 20_000
        world.clockAheadMs = -90_000L
        car.outside = 6f
        val after = app().apply { reads() }

        assertEquals(5f, after.outsideC)
        // The 5 minutes that were written are gone for sure: 1000 of the 1500 Wh are left.
        assertEquals(1000, after.reserve())
    }

    @Test
    fun `a head unit that boots with its clock not set - the first reading waits for it, then the stop is known`() {
        coldTrip(minutes = 15)

        // Up again 10 s short of a quarter of an hour later, its clock at 2019 for those 10 s.
        world.trueMs += 15 * 60_000L - 10_000L
        world.reboot()
        world.clockSet = false
        val after = app().apply { reads(); runs(9) }
        assertEquals(0, after.reserve())
        assertEquals(1, logs.count { it.startsWith("new drive") })

        world.clockSet = true
        after.runs(1)
        assertEquals(750, after.reserve())
        assertEquals("on again after 15 min off: 50 % of the reserve (0 % left when it went off, on for 15 of the last 30 min)", logs.last())
        assertEquals(20_000L, DriveStartTracker.CLOCK_WAIT_MS)
    }

    @Test
    fun `a clock that is still not set after 20 s cannot tell - a new drive, and nothing is written by it`() {
        coldTrip(minutes = 15)
        val asLeft = kept.text
        val writes = kept.saves

        world.trueMs += 15 * 60_000L
        world.reboot()
        world.clockSet = false
        car.outside = 6f
        val after = app().apply { reads(); runs(19) }
        assertEquals(0, after.reserve())
        after.runs(1)
        assertEquals(6f, after.outsideC)
        assertEquals(1425, after.reserve())
        assertEquals(listOf("the clock is not set: it cannot tell for how long the car was off", "new drive, none to go on with"), logs.takeLast(2))

        // The drive waits for the clock to be written, and is then written at once.
        after.runs(5 * 60)
        assertEquals(asLeft, kept.text)
        assertEquals(writes, kept.saves)
        world.clockSet = true
        after.runs(1)
        assertEquals(writes + 1, kept.saves)
        assertTrue(DriveStartTracker.Kept.parse(kept.text!!)!!.seenWallMs >= DriveStartTracker.MIN_WALL_MS)
    }

    @Test
    fun `with nothing kept there is nothing to wait for - a clock that is not set does not delay the first drive`() {
        world.clockSet = false
        car.outside = 5f; car.climate = true
        val first = app().apply { reads() }
        assertEquals(1500, first.reserve())
        // 2019-01-01 UTC, where an SWI69 head unit's clock starts, is before what counts as set: 2026-01-01.
        assertEquals(1_767_225_600_000L, DriveStartTracker.MIN_WALL_MS)
        assertTrue(WALL_AT_BOOT_MS < DriveStartTracker.MIN_WALL_MS && WALL_AT_START_MS > DriveStartTracker.MIN_WALL_MS)
    }

    @Test
    fun `a clock set right during the drive moves what is kept with it`() {
        val before = coldDrive(minutes = 3)
        // An hour ahead from now on; the drive is written again within two minutes.
        world.clockAheadMs = 3_600_000L
        before.runs(3 * 60)

        world.trueMs += 20_000
        val after = app().apply { reads() }
        assertEquals(before.reserve(), after.reserve())
        assertTrue(logs.last().startsWith("the drive goes on: started 6 min ago"))
    }

    @Test
    fun `a clock set right between two trips moves the first with the second`() {
        coldTrip(minutes = 5)
        val second = startsAgainAfter(minutes = 5)
        // An hour ahead from now on: both trips are written again by that clock.
        world.clockAheadMs = 3_600_000L
        second.runsAndGoesOff(5 * 60)

        val third = startsAgainAfter(minutes = 10)
        assertEquals(1000, third.reserve())
    }

    // What is written, and when

    @Test
    fun `the drive is first written after a minute and then every two minutes, not at each reading`() {
        car.outside = 5f
        val drive = app().apply { reads(); runs(59) }
        assertEquals(0, kept.saves)
        drive.runs(1)
        assertEquals(1, kept.saves)
        drive.runs(59 * 60)
        assertEquals(1 + 29, kept.saves)
        assertEquals(60_000L, DriveStartTracker.SETTLE_MS)
        assertEquals(2 * 60_000L, DriveStartTracker.SAVE_EVERY_MS)
    }

    @Test
    fun `a reading that comes late is written at once`() {
        val drive = app().apply { reads(); runs(70) }
        assertEquals(1, kept.saves)
        car.outside = 5f
        drive.runs(1)
        assertEquals(2, kept.saves)

        world.trueMs += 5_000
        car.outside = null
        assertEquals(5f, app().apply { reads() }.outsideC)
    }

    @Test
    fun `switched on again, nothing is written for a minute - then the trips of the half hour with it`() {
        coldTrip(minutes = 5)
        val writes = kept.saves

        val second = startsAgainAfter(minutes = 5).apply { runs(59) }
        assertEquals(writes, kept.saves)
        second.runs(1)
        assertEquals(writes + 1, kept.saves)

        val written = DriveStartTracker.Kept.parse(kept.text!!)!!
        assertEquals(false, written.wentOff)
        assertEquals(0.8333f, written.share, 0.0001f)
        // The first trip, 5 minutes long, ended 5 minutes before this one started.
        assertEquals(listOf(written.startWallMs - 10 * 60_000L to written.startWallMs - 5 * 60_000L), written.earlier)
        assertEquals(written.seenWallMs - 60_000L, written.startWallMs)
    }

    @Test
    fun `a head unit that said it shut down but is still up two minutes later did not`() {
        val drive = coldTrip(minutes = 5)
        assertEquals(true, DriveStartTracker.Kept.parse(kept.text!!)!!.wentOff)

        drive.runs(119)
        assertEquals(true, DriveStartTracker.Kept.parse(kept.text!!)!!.wentOff)
        drive.runs(1)
        assertEquals(false, DriveStartTracker.Kept.parse(kept.text!!)!!.wentOff)
    }

    @Test
    fun `without a place to keep it a drive lasts as long as the app`() {
        car.outside = 5f
        DriveStartTracker(car, wallClock = { world.wallMs }).apply { reads(); runs(60) }
        world.trueMs += 20_000
        car.outside = 9f
        val after = DriveStartTracker(car, wallClock = { world.wallMs }).apply { reads() }
        assertEquals(9f, after.outsideC)
    }

    @Test
    fun `a damaged or foreign text is no drive, never a wrong one`() {
        val nineLegs = (1..9).joinToString(" ") { "${it * 10}:${it * 10 + 5}" }
        val notADrive = listOf(
            "", " ", "drive", "2", "2 2000 on 1000 1.0", "2 2000 on 1000 1.0 - - - -",
            // The format before the legs, and one from later.
            "1 2000 1000 - - - -", "3 2000 on 1000 1.0 - - - - -",
            "2 1000 on 2000 1.0 - - - - -", "2 x on 1000 1.0 - - - - -", "2 2000 on y 1.0 - - - - -",
            "2 2000 maybe 1000 1.0 - - - - -", "2 2000 1000 1.0 - - - - -",
            "2 2000 on 1000 1.5 - - - - -", "2 2000 on 1000 -0.1 - - - - -", "2 2000 on 1000 NaN - - - - -", "2 2000 on 1000 - - - - - -",
            "2 2000 on 1000 1.0 z - - - -", "2 2000 on 1000 1.0 - - - - z",
            // Earlier legs: without an end, ending before they start, overlapping, after this one started, too many.
            "2 2000 on 1000 1.0 - - - - - 500", "2 2000 on 1000 1.0 - - - - - 600:500", "2 2000 on 1000 1.0 - - - - - 100:300 200:400",
            "2 2000 on 1000 1.0 - - - - - 900:1100", "2 2000 on 1000 1.0 - - - - - a:b", "2 2000 on 1000 1.0 - - - - - 1:2:3",
            "2 2000 on 1000 1.0 - - - - - $nineLegs",
        )
        for (text in notADrive) {
            assertNull("\"$text\"", DriveStartTracker.Kept.parse(text))
            kept.text = text
            car.outside = 6f; car.climate = true
            val after = app().apply { reads() }
            assertEquals("\"$text\"", 6f, after.outsideC)
            assertEquals("\"$text\"", 1425, after.reserve())
        }
    }

    @Test
    fun `a value out of its range is kept as missing`() {
        assertEquals(
            DriveStartTracker.Kept(2000, false, 1000, 1f, null, null, null, null, null),
            DriveStartTracker.Kept.parse("2 2000 on 1000 1.0 -5.0 Infinity 500.0 -99.0 NaN"),
        )
        assertEquals(
            DriveStartTracker.Kept(2000, true, 1000, 0.5f, 30_000.5f, 30_007f, 18f, -3.5f, 2f, listOf(100L to 400L, 600L to 1000L)),
            DriveStartTracker.Kept.parse("2 2000 off 1000 0.5 30000.5 30007.0 18.0 -3.5 2.0 100:400 600:1000\n"),
        )
    }

    @Test
    fun `what is kept reads back as it was written`() {
        forAll({ r ->
            val seen = r.longIn(0L..4_000_000_000_000L)
            val start = seen - r.longIn(0L..24 * 3_600_000L)
            // The trips before this one, the last first: each over before the next one starts.
            var before = start
            val earlier = List(r.intIn(0..DriveStartTracker.MAX_EARLIER)) {
                val to = before - r.longIn(0L..600_000L)
                before = to - r.longIn(0L..1_800_000L)
                before to to
            }.reversed()
            DriveStartTracker.Kept(
                seen, r.nextBoolean(), start, r.floatIn(0f, 1f),
                r.orNull { r.floatIn(0f, 999_999f) },
                r.orNull { r.floatIn(0f, 999_999f) },
                r.orNull { r.floatIn(-40f, 80f) },
                r.orNull { r.floatIn(-40f, 60f) },
                r.orNull { r.floatIn(-40f, 80f) },
                earlier,
            )
        }) { drive ->
            assertEquals(drive, DriveStartTracker.Kept.parse(drive.format()))
        }
    }

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the file gives back what it was given, and nothing when it cannot`() {
        val store = DriveStartFile(File(folder.root, "drive_start"))
        assertNull(store.load())
        store.save("2 2000 on 1000 1.0 - - - 5.0 -")
        assertEquals("2 2000 on 1000 1.0 - - - 5.0 -", store.load())
        store.save("2 3000 off 1000 1.0 - - - 5.0 -")
        assertEquals("2 3000 off 1000 1.0 - - - 5.0 -", store.load())

        // A folder in its place: nothing kept, nothing thrown.
        val blocked = DriveStartFile(folder.newFolder("taken"))
        blocked.save("2 2000 on 1000 1.0 - - - 5.0 -")
        assertNull(blocked.load())
    }

    @Test
    fun `the drive goes on from the file as from memory`() {
        val file = DriveStartFile(File(folder.root, "drive_start"))
        car.outside = 5f; car.climate = true
        DriveStartTracker(car, wallClock = { world.wallMs }).apply { store = file; reads(); runs(4 * 60) }

        world.trueMs += 60_000
        world.reboot()
        car.outside = 9f
        val after = DriveStartTracker(car, wallClock = { world.wallMs }).apply { store = file; reads() }
        assertEquals(5f, after.outsideC)
        assertEquals(1000, after.reserve())
    }

    @Test
    fun `a stop is set aside from the file as from memory`() {
        val file = DriveStartFile(File(folder.root, "drive_start"))
        car.outside = 5f; car.climate = true
        DriveStartTracker(car, wallClock = { world.wallMs }).apply { store = file; reads(); runsAndGoesOff(15 * 60) }

        world.trueMs += 15 * 60_000L
        world.reboot()
        val after = DriveStartTracker(car, wallClock = { world.wallMs }).apply { store = file; reads() }
        assertEquals(750, after.reserve())
    }

    // Whatever the trips

    private data class Stop(val droveS: Int, val stopMs: Long, val rebooted: Boolean)

    @Test
    fun `a stop of 28 minutes or less always keeps the drive's temperatures, one of more than 30 never`() {
        forAll({ r -> Stop(r.intIn(0..10 * 60), r.longIn(0L..45 * 60_000L), r.nextBoolean()) }, cases = 400) { c ->
            val car = FakeStartCar().apply { outside = 5f }
            val world = World()
            val kept = Memory()
            fun app() = DriveStartTracker(car, wallClock = { world.wallMs }).also { it.store = kept }

            val first = app()
            first.onReading(world.sinceBootMs)
            repeat(c.droveS) {
                world.trueMs += 1_000
                first.onReading(world.sinceBootMs)
            }
            world.trueMs += c.stopMs
            if (c.rebooted) world.reboot()
            car.outside = 9f
            val second = app()
            second.onReading(world.sinceBootMs)

            // In between, it depends on when the drive was last written: up to two minutes before the stop.
            when {
                // Seen for less than a minute, nothing was kept: a new drive whatever the stop.
                c.droveS * 1_000L < DriveStartTracker.SETTLE_MS -> assertEquals(9f, second.outsideC)
                c.stopMs <= DriveStartTracker.GAP_MS - DriveStartTracker.SAVE_EVERY_MS -> assertEquals(5f, second.outsideC)
                c.stopMs > DriveStartTracker.GAP_MS -> assertEquals(9f, second.outsideC)
            }
        }
    }

    private data class Interruption(
        val droveS: Int, val kmDriven: Float, val offMs: Long, val rebooted: Boolean, val laterS: Int,
        val outside: Float?, val pack: Float?, val climate: Boolean, val ac: Boolean?,
    )

    private fun interruption(r: Random) = Interruption(
        // A minute at least: before that, nothing is kept.
        droveS = r.intIn(60..20 * 60),
        kmDriven = r.floatIn(0f, 20f),
        // What the app or the head unit takes to come back; the drive was written up to two minutes before.
        offMs = r.longIn(0L..DriveStartTracker.RESTART_MS),
        rebooted = r.nextBoolean(),
        laterS = r.intIn(0..5 * 60),
        outside = r.orNull { r.floatIn(-40f, 60f) },
        pack = r.orNull { r.floatIn(-40f, 80f) },
        climate = r.nextBoolean(),
        ac = r.orNull { r.nextBoolean() },
    )

    private data class Moment(val keptBefore: Boolean, val offMs: Long, val seenS: Int, val offAtS: Int?)

    @Test
    fun `seen for less than a minute, the app writes nothing whatever was kept and whenever it goes off`() {
        forAll({ r ->
            Moment(r.nextBoolean(), r.longIn(0L..3 * 3_600_000L), r.intIn(0..59), r.orNull { r.intIn(0..59) })
        }, cases = 300) { c ->
            val car = FakeStartCar().apply { outside = 5f }
            val world = World()
            val kept = Memory()
            fun app() = DriveStartTracker(car, wallClock = { world.wallMs }).also { it.store = kept }

            if (c.keptBefore) {
                val drive = app()
                drive.onReading(world.sinceBootMs)
                repeat(5 * 60) {
                    world.trueMs += 1_000
                    drive.onReading(world.sinceBootMs)
                }
            }
            val asLeft = kept.text
            val writes = kept.saves

            world.trueMs += c.offMs
            world.reboot()
            val moment = app()
            if (c.offAtS == 0) moment.carGoingOff()
            moment.onReading(world.sinceBootMs)
            for (s in 1..c.seenS) {
                if (c.offAtS == s) moment.carGoingOff()
                world.trueMs += 1_000
                moment.onReading(world.sinceBootMs)
            }

            assertEquals(asLeft, kept.text)
            assertEquals(writes, kept.saves)
        }
    }

    @Test
    fun `interrupted on the road at any moment, the reserve is what it would have been`() {
        forAll(::interruption, cases = 300) { c ->
            val car = FakeStartCar().apply { odometer = 30_000f; outside = c.outside; pack = c.pack; climate = c.climate; ac = c.ac }
            val world = World()
            val kept = Memory()
            // The app that nothing interrupts, on a head unit that never reboots, next to the one that is.
            val never = DriveStartTracker(car, wallClock = { world.wallMs })
            val first = DriveStartTracker(car, wallClock = { world.wallMs }).also { it.store = kept }
            never.onReading(world.sinceFirstBootMs)
            first.onReading(world.sinceBootMs)
            repeat(c.droveS) {
                world.trueMs += 1_000
                never.onReading(world.sinceFirstBootMs)
                first.onReading(world.sinceBootMs)
            }
            car.odometer = 30_000f + c.kmDriven

            world.trueMs += c.offMs
            if (c.rebooted) world.reboot()
            val second = DriveStartTracker(car, wallClock = { world.wallMs }).also { it.store = kept }
            never.onReading(world.sinceFirstBootMs)
            second.onReading(world.sinceBootMs)
            repeat(c.laterS) {
                world.trueMs += 1_000
                never.onReading(world.sinceFirstBootMs)
                second.onReading(world.sinceBootMs)
            }

            assertEquals(never.reserveWh(world.sinceFirstBootMs, routeKm = null), second.reserveWh(world.sinceBootMs, routeKm = null))
            assertEquals(never.describe(), second.describe())
        }
    }

    private data class Trip(val onS: Int, val offMs: Long, val rebooted: Boolean)

    @Test
    fun `whatever the trips and stops, each start sets aside what the time on and off says`() {
        forAll({ r ->
            List(r.intIn(1..6)) { Trip(r.intIn(61..25 * 60), r.longIn(0L..40 * 60_000L), r.nextBoolean()) }
        }, cases = 300) { trips ->
            // 5 °C with the heating on: 1500 Wh for a cold car. In town: the odometer hardly moves.
            val car = FakeStartCar().apply { outside = 5f; climate = true; odometer = 30_000f }
            val world = World()
            val kept = Memory()
            fun app() = DriveStartTracker(car, wallClock = { world.wallMs }).also { it.store = kept }

            // The same worked out apart, from when the car was really on.
            var share = 1.0
            val on = mutableListOf<Pair<Long, Long>>()
            var startMs = world.trueMs
            var tracker = app()
            tracker.onReading(world.sinceBootMs)
            for (trip in trips) {
                repeat(trip.onS - 1) {
                    world.trueMs += 1_000
                    tracker.onReading(world.sinceBootMs)
                }
                tracker.carGoingOff()
                world.trueMs += 1_000
                tracker.onReading(world.sinceBootMs)
                val wentOffMs = world.trueMs
                val left = max(0.0, share - (wentOffMs - startMs) / FADE_MS.toDouble())
                val before = tracker.reserveWh(world.sinceBootMs, routeKm = null)
                assertEquals(1500 * left, before.toDouble(), 1.0)
                on += startMs to wentOffMs

                world.trueMs += trip.offMs
                if (trip.rebooted) world.reboot()
                tracker = app()
                tracker.onReading(world.sinceBootMs)
                startMs = world.trueMs
                val from = startMs - HALF_HOUR_MS
                val onMs = on.sumOf { max(0L, it.second - max(it.first, from)) }
                val byTimeOff = 1.0 - onMs / HALF_HOUR_MS.toDouble()
                share = if (trip.offMs > HALF_HOUR_MS) 1.0 else min(byTimeOff, left + trip.offMs / HALF_HOUR_MS.toDouble())

                val after = tracker.reserveWh(world.sinceBootMs, routeKm = null)
                assertEquals(1500 * share, after.toDouble(), 1.0)
                // A stop never takes from the reserve, and never gives more than the time off in the last half hour.
                assertTrue(after >= before)
                assertTrue(after <= 1500 * byTimeOff + 1.0)
            }
        }
    }

    private companion object {
        /** 2026-12-11 08:00 UTC: any moment the clock can read. */
        const val WALL_AT_START_MS = 1_796_976_000_000L
        /** 2019-01-01 00:00 UTC: where the clock of an SWI69 head unit starts at each boot. */
        const val WALL_AT_BOOT_MS = 1_546_300_800_000L
        const val BOOTED_BEFORE_MS = 1_000_000L
        const val BOOT_TAKES_MS = 30_000L
        const val FADE_MS = 15 * 60_000L
        const val HALF_HOUR_MS = 30 * 60_000L
    }
}
