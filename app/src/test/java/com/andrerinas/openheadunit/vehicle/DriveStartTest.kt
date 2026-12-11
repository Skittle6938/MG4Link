package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A car that says what the test tells it to, and counts how often it is asked. */
internal class FakeStartCar : DriveStartTracker.Car {
    var odometer: Float? = null
    var cabin: Float? = null
    var outside: Float? = null
    var pack: Float? = null
    var set: Float? = null
    var climate: Boolean? = null
    var ac: Boolean? = null
    var cabinAsked = 0
    var outsideAsked = 0
    var packAsked = 0

    override fun odometerKm() = odometer
    override fun cabinC() = cabin.also { cabinAsked++ }
    override fun outsideC() = outside.also { outsideAsked++ }
    override fun packC() = pack.also { packAsked++ }
    override fun setC() = set
    override fun climateOn() = climate
    override fun acOn() = ac
}

/**
 * The start of a drive as the car gives it, one reading per second. On an SWI69 car (2026-12-11),
 * the app restarted by an update read the car 2 s later, before its climate service answered: the
 * outside temperature was never asked again, and the start reserve stayed at its base all drive.
 */
class DriveStartTest {

    private val car = FakeStartCar()
    private val start = DriveStartTracker(car)

    /** The first reading: any time since boot will do. */
    private val t0 = 1_000_000L

    private fun at(seconds: Int) = t0 + seconds * 1_000L

    /** One reading per second, from [fromS] to [toS] seconds after the first. */
    private fun readings(fromS: Int, toS: Int, tracker: DriveStartTracker = start) {
        for (s in fromS..toS) tracker.onReading(at(s))
    }

    @Test
    fun `before the first reading nothing is set aside`() {
        assertEquals(0, start.reserveWh(t0, routeKm = null))
    }

    @Test
    fun `a car that answers at once is read at the start, and what it says later changes nothing`() {
        car.outside = 5f; car.pack = 8f; car.cabin = 6f
        start.onReading(t0)
        car.outside = 9f; car.pack = 12f; car.cabin = 20f
        readings(1, 600)
        assertEquals(5f, start.outsideC)
        assertEquals(8f, start.packC)
        assertEquals(6f, start.cabinC)
        // Each was asked once: answered, a reading is not asked again.
        assertEquals(1, car.outsideAsked)
        assertEquals(1, car.packAsked)
        assertEquals(1, car.cabinAsked)
    }

    @Test
    fun `the app has just started and the car answers 15 s later - the reserve then counts the cold`() {
        start.onReading(t0)
        // Nothing answers yet: the base alone, as it stayed for the whole drive until 2.3.1-beta2.
        assertEquals(300, start.reserveWh(t0, routeKm = null))
        readings(1, 14)
        assertNull(start.outsideC)

        car.outside = 5f; car.climate = true; car.odometer = 12_345f
        readings(15, 16)
        assertEquals(5f, start.outsideC)
        // 300 Wh + 75 Wh for each of the 16 degrees to 21 °C, less the 16 s already gone of 15 min.
        assertEquals(1473, start.reserveWh(at(16), routeKm = null))
    }

    @Test
    fun `a cold pack that answers late is counted too`() {
        car.outside = 3f
        start.onReading(t0)
        readings(1, 30)
        car.pack = -5f
        start.onReading(at(31))
        assertEquals(-5f, start.packC)
        // 300 Wh + 100 Wh for each of the 10 degrees under 5 °C, climate off.
        assertEquals(1300, StartReserve.fullWh(start.climateOn, start.setC, start.cabinC, start.outsideC, start.packC, start.acOn))
    }

    @Test
    fun `the cabin is asked again for one minute only, the outside temperature stands in after that`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        readings(1, 90)
        // A minute and a half of heating later, the cabin is no longer the start's.
        car.cabin = 18f
        readings(91, 120)
        assertNull(start.cabinC)
        assertEquals(1500, StartReserve.fullWh(start.climateOn, start.setC, start.cabinC, start.outsideC, start.packC, start.acOn))

        // Within the minute it is the start's.
        val soonCar = FakeStartCar().apply { outside = 5f; climate = true }
        val soon = DriveStartTracker(soonCar)
        soon.onReading(t0)
        readings(1, 59, soon)
        soonCar.cabin = 9f
        soon.onReading(at(60))
        assertEquals(9f, soon.cabinC)
    }

    @Test
    fun `a car that never answers is asked for as long as the reserve lasts, not longer`() {
        start.onReading(t0)
        readings(1, 20 * 60)
        val cabinSeconds = (DriveStartTracker.CABIN_RETRY_MS / 1_000).toInt()
        val reserveSeconds = (DriveStartTracker.RETRY_MS / 1_000).toInt()
        assertEquals(15 * 60, reserveSeconds)
        assertEquals(1 + cabinSeconds, car.cabinAsked)
        assertEquals(1 + reserveSeconds, car.outsideAsked)
        assertEquals(1 + reserveSeconds, car.packAsked)

        // An answer after that comes too late to matter: the reserve is spent.
        car.outside = 5f; car.pack = 2f; car.cabin = 4f
        readings(20 * 60 + 1, 21 * 60)
        assertNull(start.outsideC)
        assertNull(start.packC)
        assertNull(start.cabinC)
        assertEquals(1 + reserveSeconds, car.outsideAsked)
        assertEquals(0, start.reserveWh(at(21 * 60), routeKm = null))
    }

    @Test
    fun `a reading out of its range is as good as none and is asked again`() {
        // -10000 is what the car's climate service gives for a temperature it does not hold.
        car.outside = -10_000f; car.pack = Float.NaN; car.cabin = 500f
        start.onReading(t0)
        assertNull(start.outsideC)
        assertNull(start.packC)
        assertNull(start.cabinC)
        car.outside = 4.5f; car.pack = 7f; car.cabin = 6f
        start.onReading(at(1))
        assertEquals(4.5f, start.outsideC)
        assertEquals(7f, start.packC)
        assertEquals(6f, start.cabinC)
    }

    @Test
    fun `readings up to half an hour apart are one drive with its temperatures, further apart a new one`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        readings(1, 20 * 60)
        assertEquals(0, start.reserveWh(at(20 * 60), routeKm = null))

        // Off for half an hour: as cold as before the drive, and the whole reserve again at its temperatures.
        car.outside = 9f
        val sameDrive = at(20 * 60) + DriveStartTracker.GAP_MS
        start.onReading(sameDrive)
        assertEquals(5f, start.outsideC)
        assertEquals(1500, start.reserveWh(sameDrive, routeKm = null))

        // 300 Wh + 75 Wh for each of the 12 degrees to 21 °C.
        val newDrive = sameDrive + DriveStartTracker.GAP_MS + 1
        start.onReading(newDrive)
        assertEquals(9f, start.outsideC)
        assertEquals(1200, start.reserveWh(newDrive, routeKm = null))
        assertEquals(30 * 60_000L, DriveStartTracker.GAP_MS)
    }

    @Test
    fun `a head unit that sleeps with the car - the readings stop and come back, and the share follows the stop`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        readings(1, 15 * 60)

        // 15 minutes without a reading, the app still in memory: on for 15 of the last 30 minutes.
        val back = at(15 * 60) + 15 * 60_000L
        start.onReading(back)
        assertEquals(750, start.reserveWh(back, routeKm = null))
        // The cabin is no longer a parked car's: it is not asked again as at the drive's start.
        val asked = car.cabinAsked
        start.onReading(back + 1_000)
        assertEquals(asked, car.cabinAsked)
    }

    @Test
    fun `a minute and a half without a reading is not a stop, a second more is one`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        readings(1, 5 * 60)
        val late = at(5 * 60) + DriveStartTracker.RESTART_MS
        start.onReading(late)
        // 6 and a half of the 15 minutes are gone.
        assertEquals(850, start.reserveWh(late, routeKm = null))
        assertEquals(90_000L, DriveStartTracker.RESTART_MS)

        val otherCar = FakeStartCar().apply { outside = 5f; climate = true }
        val other = DriveStartTracker(otherCar)
        other.onReading(t0)
        readings(1, 5 * 60, other)
        val stopped = at(5 * 60) + DriveStartTracker.RESTART_MS + 1_000
        other.onReading(stopped)
        // Two thirds were left, and 91 s off give 91/1800 back.
        assertEquals(1076, other.reserveWh(stopped, routeKm = null))
    }

    @Test
    fun `of more than eight trips in the half hour the oldest are forgotten, and more is set aside`() {
        car.outside = 5f; car.climate = true
        var s = 0
        start.onReading(at(s))
        repeat(10) {
            // 30 s on, 100 s off.
            readings(s + 1, s + 30)
            s += 130
            start.onReading(at(s))
        }
        // 10 trips of 30 s in the last 22 minutes, of which the last 8 count: on for 4 minutes, not 5.
        assertEquals(1300, start.reserveWh(at(s), routeKm = null))
        assertEquals(8, DriveStartTracker.MAX_EARLIER)
    }

    @Test
    fun `a version without a heat pump sets more aside to heat`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        assertEquals(1500, start.reserveWh(t0, routeKm = null))
        start.heatPump = false
        assertEquals(2100, start.reserveWh(t0, routeKm = null))
    }

    @Test
    fun `the start says what share of the reserve it set aside`() {
        assertEquals("climate=off ac=- set=- cabin=- outside=- pack=- share=-", start.describe())
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        start.reserveWh(t0, routeKm = null)
        assertEquals("climate=on ac=- set=- cabin=- outside=5.0 pack=- share=100%", start.describe())

        readings(1, 15 * 60)
        val back = at(15 * 60) + 15 * 60_000L
        start.onReading(back)
        assertEquals("climate=on ac=- set=- cabin=- outside=5.0 pack=- share=50%", start.describe())
    }

    @Test
    fun `a new drive forgets the temperatures of the one before`() {
        car.outside = 5f; car.pack = 3f; car.cabin = 4f
        start.onReading(t0)
        readings(1, 10)

        // 45 minutes off, and the car does not answer at once when it wakes up.
        car.outside = null; car.pack = null; car.cabin = null
        val wake = at(10) + 45 * 60_000L
        start.onReading(wake)
        assertNull(start.outsideC)
        assertNull(start.packC)
        assertNull(start.cabinC)

        car.outside = 12f
        start.onReading(wake + 1_000)
        assertEquals(12f, start.outsideC)
    }

    @Test
    fun `the climate, its air conditioning and its setpoint follow what the car says now`() {
        car.outside = 30f; car.climate = false
        start.onReading(t0)
        assertEquals(300, start.reserveWh(t0, routeKm = null))

        car.climate = true; car.ac = true
        assertEquals(435, start.reserveWh(t0, routeKm = null))
        car.set = 25f
        assertEquals(375, start.reserveWh(t0, routeKm = null))
        car.ac = false
        assertEquals(300, start.reserveWh(t0, routeKm = null))

        // The service stops answering: the last state it gave stays.
        car.ac = true
        assertEquals(375, start.reserveWh(t0, routeKm = null))
        car.climate = null; car.ac = null; car.set = null
        assertEquals(375, start.reserveWh(t0, routeKm = null))
    }

    @Test
    fun `the reserve fades with the km driven since the odometer was first read`() {
        car.outside = 5f; car.climate = true
        start.onReading(t0)
        // The odometer answers 3 s later: the km count from there, the minutes from the start.
        car.odometer = 20_000f
        readings(1, 3)
        car.odometer = 20_007.5f
        assertEquals(750, start.reserveWh(at(4), routeKm = null))
    }

    private data class Late(
        val answersAtS: Int, val outside: Float, val pack: Float?, val cabin: Float?, val set: Float?,
        val climate: Boolean, val ac: Boolean?, val laterS: Int,
    )

    private fun FakeStartCar.give(c: Late) {
        outside = c.outside; pack = c.pack; cabin = c.cabin; set = c.set; climate = c.climate; ac = c.ac
    }

    /** A parked car whose services start to answer [Late.answersAtS] seconds after the first reading. */
    private fun lateCase(r: java.util.Random): Late {
        val answersAtS = r.intIn(0..15 * 60)
        return Late(
            answersAtS,
            outside = r.floatIn(-40f, 60f),
            pack = r.orNull { r.floatIn(-40f, 80f) },
            // The cabin only counts when it answers in its first minute.
            cabin = if (answersAtS <= 60) r.orNull { r.floatIn(-40f, 80f) } else null,
            set = r.orNull { r.floatIn(10f, 35f) },
            climate = r.nextBoolean(),
            ac = r.orNull { r.nextBoolean() },
            laterS = r.intIn(0..120),
        )
    }

    @Test
    fun `answered late or at once, the reserve is the same from the answer on`() {
        forAll(::lateCase, cases = 300) { c ->
            val lateCar = FakeStartCar().apply { odometer = 30_000f }
            val late = DriveStartTracker(lateCar)
            val atOnceCar = FakeStartCar().apply { odometer = 30_000f; give(c) }
            val atOnce = DriveStartTracker(atOnceCar)
            val last = c.answersAtS + c.laterS
            for (s in 0..last) {
                if (s == c.answersAtS) lateCar.give(c)
                late.onReading(at(s))
                atOnce.onReading(at(s))
            }
            assertEquals(atOnce.reserveWh(at(last), routeKm = null), late.reserveWh(at(last), routeKm = null))
            // Read after the reserve, as the log does: it is the reserve that reads the climate live.
            assertEquals(atOnce.describe(), late.describe())
        }
    }

    @Test
    fun `the first outside temperature given while the reserve lasts is the drive's, whatever follows`() {
        forAll({ r -> Triple(r.intIn(0..15 * 60), r.floatIn(-40f, 60f), r.orNull { r.floatIn(-40f, 60f) }) }, cases = 300) { (answersAtS, first, then) ->
            val car = FakeStartCar()
            val start = DriveStartTracker(car)
            for (s in 0..answersAtS + 30) {
                if (s == answersAtS) car.outside = first
                if (s == answersAtS + 1) car.outside = then
                start.onReading(at(s))
                assertEquals(if (s < answersAtS) null else first, start.outsideC)
            }
        }
    }
}
