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

/**
 * A drive across what interrupts the app: restarted on the road, the head unit rebooting, a short
 * stop with the head unit off. Each was a new start for an app that only had its memory, and since
 * the temperatures are asked again (DriveStartTest) a whole reserve would be set aside again in a
 * warm car. The drive is kept with the time the car was last seen, to within two minutes.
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
        private var bootAtMs = -BOOTED_BEFORE_MS

        val wallMs get() = WALL_AT_START_MS + trueMs + clockAheadMs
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

    private fun DriveStartTracker.reserve() = reserveWh(world.sinceBootMs, routeKm = null)

    /** A drive at 5 °C with the heating on (1500 Wh set aside), [minutes] long so far. */
    private fun coldDrive(minutes: Int): DriveStartTracker {
        car.outside = 5f; car.climate = true; car.odometer = 30_000f
        return app().apply { reads(); runs(minutes * 60) }
    }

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
        assertEquals("the drive goes on: started 5 min ago, the car last seen 80 s ago", logs.last())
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
    fun `a stop of 25 minutes with the head unit off is the same drive`() {
        coldDrive(minutes = 10)

        world.trueMs += 25 * 60_000L
        world.reboot()
        car.outside = 4f
        val after = app().apply { reads() }

        // Still the drive that started 35 minutes ago: its reserve is spent, and none is set aside again.
        assertEquals(5f, after.outsideC)
        assertEquals(0, after.reserve())
        assertTrue(logs.last().startsWith("the drive goes on"))
    }

    @Test
    fun `the car going off is written at once - a stop of 29 minutes is then the same drive`() {
        val drive = coldDrive(minutes = 11).apply { runs(30) }
        // The head unit shuts down with the car: one more reading, and it is off.
        drive.carGoingOff()
        drive.runs(1)

        world.trueMs += 29 * 60_000L
        world.reboot()
        car.outside = 4f
        val after = app().apply { reads() }

        assertEquals(5f, after.outsideC)
        assertEquals("the drive goes on: started 40 min ago, the car last seen 1740 s ago", logs.last())
    }

    @Test
    fun `cut off without a word, the stop counts from the last write - 29 minutes can be a new drive`() {
        coldDrive(minutes = 11).apply { runs(30) }

        // Last written a minute and a half before: the 29 minutes off count as 30 and a half.
        world.trueMs += 29 * 60_000L
        world.reboot()
        car.outside = 4f
        val after = app().apply { reads() }

        assertEquals(4f, after.outsideC)
        assertEquals("new drive, the car was last seen 30 min ago", logs.last())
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
        assertEquals("new drive, the car was last seen 45 min ago", logs.last())
    }

    @Test
    fun `restarted before the car answered, the app still asks`() {
        val before = app().apply { reads(); runs(5) }
        assertNull(before.outsideC)

        world.trueMs += 3_000
        val after = app().apply { reads() }
        assertNull(after.outsideC)
        car.outside = 5f; car.climate = true
        after.runs(1)
        assertEquals(5f, after.outsideC)
        // 9 s of the 15 min are gone since the start, which the restart did not move.
        assertEquals(1485, after.reserve())
    }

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
        assertTrue(logs.any { it.startsWith("the clock went back 8 min") })
    }

    @Test
    fun `a clock a minute behind was only set right - the drive goes on`() {
        coldDrive(minutes = 5)

        // Last written 4 min after the start; 80 s later the clock reads 10 s before that.
        world.trueMs += 20_000
        world.clockAheadMs = -90_000L
        car.outside = 6f
        val after = app().apply { reads() }

        assertEquals(5f, after.outsideC)
        // The 4 minutes that were written are gone for sure: 1100 of the 1500 Wh are left.
        assertEquals(1100, after.reserve())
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
    fun `the drive is written when it starts and then every two minutes, not at each reading`() {
        car.outside = 5f
        val drive = app().apply { reads() }
        assertEquals(1, kept.saves)
        drive.runs(60 * 60)
        assertEquals(1 + 30, kept.saves)
        assertEquals(2 * 60_000L, DriveStartTracker.SAVE_EVERY_MS)
    }

    @Test
    fun `a reading that comes late is written at once`() {
        val drive = app().apply { reads(); runs(14) }
        assertEquals(1, kept.saves)
        car.outside = 5f
        drive.runs(1)
        assertEquals(2, kept.saves)

        world.trueMs += 5_000
        car.outside = null
        assertEquals(5f, app().apply { reads() }.outsideC)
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
        val notADrive = listOf(
            "", " ", "drive", "1", "1 2000 1000", "1 2000 1000 - - -", "1 2000 1000 - - - - -",
            "2 2000 1000 - - - -", "1 1000 2000 - - - -", "1 x 1000 - - - -", "1 2000 y - - - -", "1 2000 1000 z - - -",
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
            DriveStartTracker.Kept(2000, 1000, null, null, null, null),
            DriveStartTracker.Kept.parse("1 2000 1000 -5.0 500.0 -99.0 NaN"),
        )
        assertEquals(
            DriveStartTracker.Kept(2000, 1000, 30_000.5f, 18f, -3.5f, 2f),
            DriveStartTracker.Kept.parse("1 2000 1000 30000.5 18.0 -3.5 2.0\n"),
        )
    }

    @Test
    fun `what is kept reads back as it was written`() {
        forAll({ r ->
            val seen = r.longIn(0L..4_000_000_000_000L)
            DriveStartTracker.Kept(
                seen, seen - r.longIn(0L..24 * 3_600_000L),
                r.orNull { r.floatIn(0f, 999_999f) },
                r.orNull { r.floatIn(-40f, 80f) },
                r.orNull { r.floatIn(-40f, 60f) },
                r.orNull { r.floatIn(-40f, 80f) },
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
        store.save("1 2000 1000 - - 5.0 -")
        assertEquals("1 2000 1000 - - 5.0 -", store.load())
        store.save("1 3000 1000 - - 5.0 -")
        assertEquals("1 3000 1000 - - 5.0 -", store.load())

        // A folder in its place: nothing kept, nothing thrown.
        val blocked = DriveStartFile(folder.newFolder("taken"))
        blocked.save("1 2000 1000 - - 5.0 -")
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

    private data class Stop(val droveS: Int, val stopMs: Long, val rebooted: Boolean)

    @Test
    fun `a stop of 28 minutes or less is always the same drive, one of more than 30 always a new one`() {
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
        droveS = r.intIn(0..20 * 60),
        kmDriven = r.floatIn(0f, 20f),
        offMs = r.longIn(0L..25 * 60_000L),
        rebooted = r.nextBoolean(),
        laterS = r.intIn(0..5 * 60),
        outside = r.orNull { r.floatIn(-40f, 60f) },
        pack = r.orNull { r.floatIn(-40f, 80f) },
        climate = r.nextBoolean(),
        ac = r.orNull { r.nextBoolean() },
    )

    @Test
    fun `interrupted at any moment for up to 25 minutes, the reserve is what it would have been`() {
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

    private companion object {
        /** 2026-12-11 08:00 UTC: any moment the clock can read. */
        const val WALL_AT_START_MS = 1_797_062_400_000L
        const val BOOTED_BEFORE_MS = 1_000_000L
        const val BOOT_TAKES_MS = 30_000L
    }
}
