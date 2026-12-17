package com.andrerinas.openheadunit.hud

import com.andrerinas.openheadunit.vehicle.ConsumptionTrip
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast
import com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider
import com.andrerinas.openheadunit.vehicle.Mg4MapsEnergyModel
import com.andrerinas.openheadunit.vehicle.Mg4Variant
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** #86, #92: MG4Link's estimate of the battery at the next stop, over the extra map and for MG4Dash. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [28])
class ArrivalBatteryTest {

    @After fun reset() {
        ArrivalBattery.onRemaining(null, null, nowMs = 0)
        ArrivalBattery.onCar(null, 0, nowMs = 0)
    }

    /** #92's trip: a 64 kWh at 13 °C outside with the heating on. */
    private val trip = Mg4MapsEnergyModel.build(Mg4Variant.LONG_RANGE, 13f, true)

    @Test fun `the model Maps is sent, at the trip's average speed, less the start reserve`() {
        // 69 % of 61.7 kWh, 225 km in 3 h 19 (68 km/h): 25.8 kWh of road load from the battery's
        // side and 1.8 kWh of heating (540 W), with Google's own losses (8 % and 2 %), 0.9 kWh set
        // aside at the start as for Maps. Maps said 16 %: 23 % before its losses were counted.
        assertEquals(19, ArrivalBattery.estimate(42_573, 61_700, 900, trip, 225_000, 11_940))
        assertEquals(21, ArrivalBattery.estimate(42_573, 61_700, 0, trip, 225_000, 11_940))
    }

    @Test fun `the other apps' speed mix multiplies the air drag at the average speed of its band`() {
        // #114: 225 km in 3 h 19 is 68 km/h, the middle band: trips at that average speed found
        // the air drag 1.5 times what their average speed gave (town and motorway mixed).
        val mix = listOf(1.0, 1.5, 1.0)
        val plain = ArrivalBattery.estimateWh(42_573, 900, trip, 225_000, 11_940)!!
        val mixed = ArrivalBattery.estimateWh(42_573, 900, trip, 225_000, 11_940, mix)!!
        val speed = 225_000.0 / 11_940
        val air = trip.c * speed * speed / Mg4MapsEnergyModel.DRIVETRAIN * ConsumptionTrip.GOOGLE_ROAD * 225_000 / 3600
        assertEquals(plain - 0.5 * air, mixed, 1.0)
        val corrected = (mixed * 100 / 61_700).roundToInt()
        assertEquals(9, corrected)
        assertEquals(corrected, ArrivalBattery.estimate(42_573, 61_700, 900, trip, 225_000, 11_940, mix))
        // Another band's figure changes nothing at this speed.
        assertEquals(19, ArrivalBattery.estimate(42_573, 61_700, 900, trip, 225_000, 11_940, listOf(2.0, 1.0, 2.0)))
        // As the energy reporter gives it; an odd mix is taken as none.
        val car = Mg4EnergyProvider.EnergySnapshot(
            capacityWh = 61_700, currentWh = 42_573, rangeMeters = 330_000, batteryPercent = 69.0, rangeKm = 330)
        ArrivalBattery.onRemaining(225_000, 11_940, nowMs = 1_000)
        ArrivalBattery.onInputs(ArrivalBattery.Inputs(trip, 900, mix), nowMs = 1_000)
        assertEquals(corrected, ArrivalBattery.percent(1_000, car))
        ArrivalBattery.onInputs(ArrivalBattery.Inputs(trip, 900, listOf(1.0, Double.NaN, 1.0)), nowMs = 1_000)
        assertEquals(19, ArrivalBattery.percent(1_000, car))
    }

    @Test fun `MG4Link's own forecast for the learning keeps the figure without it`() {
        // With the learning applied, the energy reporter gives the inputs without it too.
        val learned = trip.copy(a = trip.a * 1.1f)
        ArrivalBattery.onRemaining(225_000, 11_940, nowMs = 1_000)
        ArrivalBattery.onInputs(ArrivalBattery.Inputs(learned, 990, listOf(1.0, 1.5, 1.0), ArrivalBattery.Inputs(trip, 900), live = 1.04f), nowMs = 1_000)
        val own = ArrivalBattery.own(1_000, 42_573)!!
        assertEquals(ArrivalBattery.estimateWh(42_573, 990, learned, 225_000, 11_940, listOf(1.0, 1.5, 1.0))!!.roundToInt(), own.wh)
        assertEquals(ArrivalBattery.estimateWh(42_573, 900, trip, 225_000, 11_940)!!.roundToInt(), own.rawWh)
        assertEquals(1.04f, own.inputs.live)
        // Without the learning, the two are the same.
        ArrivalBattery.onCar(trip, 900, nowMs = 1_000)
        ArrivalBattery.own(1_000, 42_573)!!.let { assertEquals(it.wh, it.rawWh) }
    }

    @Test fun `a faster trip over the same distance leaves less`() {
        // 200 km at 120 km/h (22.3 kWh/100 from the battery) or at 80 km/h (13.4 kWh/100).
        assertEquals(9, ArrivalBattery.estimate(55_000, 61_700, 0, trip, 200_000, 6_000))
        assertEquals(40, ArrivalBattery.estimate(55_000, 61_700, 0, trip, 200_000, 9_000))
    }

    @Test fun `the climate's power counts for the time left`() {
        // A Standard (no heat pump) at -10 °C, 50 km in 2 h: 2.5 kW of heating, or 400 W without it.
        val on = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, -10f, true)
        val off = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, -10f, false)
        assertEquals(60, ArrivalBattery.estimate(40_000, 49_000, 0, on, 50_000, 7_200))
        assertEquals(68, ArrivalBattery.estimate(40_000, 49_000, 0, off, 50_000, 7_200))
    }

    @Test fun `there, what is left now, and on the way no figure without the time left`() {
        assertEquals(68, ArrivalBattery.estimate(42_573, 61_700, 900, trip, 0, null)) // 67.5
        assertNull(ArrivalBattery.estimate(42_573, 61_700, 900, trip, 10_000, null))
        assertNull(ArrivalBattery.estimate(42_573, 61_700, 900, trip, 10_000, 0))
        assertNull(ArrivalBattery.estimate(42_573, 0, 900, trip, 10_000, 600))
    }

    @Test fun `never below zero`() {
        assertEquals(0, ArrivalBattery.estimate(5_000, 61_700, 0, trip, 225_000, 11_940))
    }

    @Test fun `a time left of a few seconds is taken at 140 km per hour`() {
        val glitch = ArrivalBattery.estimate(55_000, 61_700, 0, trip, 100_000, 5)!!
        val fast = ArrivalBattery.estimate(55_000, 61_700, 0, trip, 100_000, (100_000 / ArrivalBattery.MAX_SPEED).toLong())!!
        // The same road load; only the climate's 2571 s are missing from the glitch.
        assertTrue("$glitch vs $fast", glitch - fast in 0..1)
    }

    @Test fun `the climate power between the table's rows, held beyond them`() {
        val table = listOf(-10f to 2_500, 0f to 1_800, 10f to 900, 20f to 400)
        assertEquals(1_350.0, ArrivalBattery.auxWatts(table, 5f), 0.01)
        assertEquals(900.0, ArrivalBattery.auxWatts(table, 10f), 0.01)
        assertEquals(2_500.0, ArrivalBattery.auxWatts(table, -20f), 0.01)
        assertEquals(400.0, ArrivalBattery.auxWatts(table, 30f), 0.01)
        assertEquals(400.0, ArrivalBattery.auxWatts(table, null), 0.01) // 20 °C when unknown
    }

    @Test fun `the figure now needs guidance, a reading of the car and a recent model`() {
        val car = Mg4EnergyProvider.EnergySnapshot(
            capacityWh = 61_700, currentWh = 42_573, rangeMeters = 330_000, batteryPercent = 69.0, rangeKm = 330)
        assertNull(ArrivalBattery.percent(1_000, car))
        ArrivalBattery.onRemaining(225_000, 11_940, nowMs = 1_000)
        assertNull(ArrivalBattery.percent(1_000, car))
        ArrivalBattery.onCar(trip, 900, nowMs = 1_000)
        assertEquals(19, ArrivalBattery.percent(1_000, car))
        assertNull(ArrivalBattery.percent(1_000, null))
        // The model is no longer used 90 s after the energy reporter last gave it.
        ArrivalBattery.onRemaining(225_000, 11_940, nowMs = 91_001)
        assertNull(ArrivalBattery.percent(91_001, car))
    }

    @Test fun `Maps' own figure comes first while its forecast is fresh, the model after`() {
        val car = Mg4EnergyProvider.EnergySnapshot(
            capacityWh = 45_664, currentWh = 12_055, rangeMeters = 67_000, batteryPercent = 26.4, rangeKm = 67)
        ArrivalBattery.onRemaining(19_599, 1_490, nowMs = 1_000)
        ArrivalBattery.onCar(trip, 0, nowMs = 1_000)
        val model = ArrivalBattery.percent(1_000, car)
        val forecast = com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.VehicleEnergyForecast.newBuilder()
            .setForecast(com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.EnergyForecast.newBuilder()
                .setEnergyAtNextStop(com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.EnergyAtDistance.newBuilder()
                    .setDistanceMeters(19_599).setArrivalBatteryEnergyWh(9_306).setTimeToArrivalSeconds(1_490)))
            .build()
        MapsEnergyForecast.onMessage(forecast, 1_000)
        try {
            assertEquals(20, ArrivalBattery.percent(1_000, car))
            assertEquals(20, ArrivalBattery.mapsPercent(1_000, car.capacityWh))
            // Guidance ended: no figure, whatever Maps sent.
            ArrivalBattery.onRemaining(null, null, nowMs = 2_000)
            assertNull(ArrivalBattery.percent(2_000, car))
            // An old forecast gives way to the model.
            ArrivalBattery.onRemaining(19_599, 1_490, nowMs = 1_000 + MapsEnergyForecast.FRESH_MS + 1)
            ArrivalBattery.onCar(trip, 0, nowMs = 1_000 + MapsEnergyForecast.FRESH_MS + 1)
            assertEquals(model, ArrivalBattery.percent(1_000 + MapsEnergyForecast.FRESH_MS + 1, car))
        } finally {
            MapsEnergyForecast.clear()
        }
    }

    @Test fun `a remaining distance and time are kept for 30 s, then forgotten`() {
        ArrivalBattery.onRemaining(12_000, 600, nowMs = 1_000)
        assertEquals(12_000, ArrivalBattery.remaining(nowMs = 31_000))
        assertEquals(600L, ArrivalBattery.remainingSeconds(nowMs = 31_000))
        assertNull(ArrivalBattery.remaining(nowMs = 31_001))
        assertNull(ArrivalBattery.remainingSeconds(nowMs = 31_001))
    }

    @Test fun `guidance ending clears it`() {
        ArrivalBattery.onRemaining(12_000, 600, nowMs = 1_000)
        ArrivalBattery.onRemaining(null, null, nowMs = 2_000)
        assertNull(ArrivalBattery.remaining(nowMs = 2_000))
        assertNull(ArrivalBattery.remainingSeconds(nowMs = 2_000))
    }

    @Test fun `the label grows with the density the map is declared at`() {
        assertEquals(1f, ArrivalBattery.scale(104), 0.001f)
        assertEquals(160 / 104f, ArrivalBattery.scale(160), 0.001f)
    }

    /** Bottom right of the picture's area (3 design pixels from the right, 2 from the bottom), GL coordinates. */
    @Test fun `the label sits in the bottom right corner of the picture`() {
        // A 260 px picture drawn 1:1 at (0, 0), label 46 x 62 at the design size.
        assertArrayEquals(intArrayOf(260 - 3 - 46, 2, 46, 62),
            ArrivalBattery.placement(0, 0, 260, 46, 62, labelScale = 1f, pictureScale = 1f))
        // The same picture fitted twice as large into a wider surface at (100, 0).
        assertArrayEquals(intArrayOf(100 + 520 - 6 - 92, 4, 92, 124),
            ArrivalBattery.placement(100, 0, 520, 46, 62, labelScale = 1f, pictureScale = 2f))
    }

    @Test fun `the fill is green from 30 %, amber from 15 %, red below`() {
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(100))
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(30))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(29))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(15))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(14))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(0))
    }

    @Test fun `the drop keeps one size whatever the figure, narrow enough for the cluster's corner`() {
        val drops = listOf("9", "42", "100").map { ArrivalBattery.bitmap(it, 1f, 50) }
        assertEquals(1, drops.map { it.width to it.height }.toSet().size)
        // Right of Maps' centred arrival bar on the 260 px cluster map.
        assertTrue("${drops[0].width} px", drops[0].width <= 46)
        assertTrue("taller than wide", drops[0].height > drops[0].width)
        assertTrue(ArrivalBattery.bitmap("42", 2f, 42).width > drops[0].width * 1.8)
    }

    /** From the tip up in the level's colour, the dark body above; nothing round the drop. */
    @Test fun `the drop fills up from its tip, in its level's colour`() {
        val scale = 2f
        val drop = ArrivalBattery.bitmap("49", scale, 49)
        val cx = drop.width / 2
        val tip = drop.height - ArrivalBattery.ROOM * scale
        val head = tip - ArrivalBattery.HEAD * scale * 13f / 7f // the head's centre
        // The bitmap's corner is outside the round head: see-through.
        assertEquals(0, drop.getPixel(0, 0) ushr 24)
        // Half full: the level near the tip, the dark body at the top of the head.
        assertClose(ArrivalBattery.GREEN, drop.getPixel(cx, (tip - 4 * scale).toInt()))
        val body = drop.getPixel(cx, (head - 12 * scale).toInt())
        assertTrue(Integer.toHexString(body), (body ushr 24) >= 0xD0 && (body shr 16 and 0xFF) < 0x40)
        // Full: the level up to the top of the head. Nearly empty: still a red drop at the tip.
        assertClose(ArrivalBattery.GREEN, ArrivalBattery.bitmap("100", scale, 100).getPixel(cx, (head - 12 * scale).toInt()))
        assertClose(ArrivalBattery.RED, ArrivalBattery.bitmap("9", scale, 9).getPixel(cx, (tip - 2.5f * scale).toInt()))
    }

    /** The widest figures and the bolt stay inside the drop (white is only the figure and the bolt). */
    @Test fun `the figure and the bolt stay inside the drop`() {
        val scale = 2f
        for (text in listOf("88", "100", "9")) {
            val drop = ArrivalBattery.bitmap(text, scale, 50)
            val cx = drop.width - (ArrivalBattery.ROOM + ArrivalBattery.HEAD) * scale
            val cy = drop.height - ArrivalBattery.ROOM * scale - ArrivalBattery.HEAD * scale * 13f / 7f
            val radius = ArrivalBattery.HEAD * scale
            val below = radius * 13f / 7f
            val outline = 0.7f * scale // half the outline's width
            // The drop's half-width at each height under the head's centre, from its side curve.
            val side = (0..2000).map { i ->
                val t = i / 2000f
                val u = 1 - t
                (3 * u * u * t * 0.75f * radius + 3 * u * t * t * below + t * t * t * below) to
                    (radius * u * u * u + 3 * radius * u * u * t)
            }
            var white = 0
            for (y in 0 until drop.height) for (x in 0 until drop.width) {
                val pixel = drop.getPixel(x, y)
                if ((pixel shr 16 and 0xFF) < 0xF8 || (pixel shr 8 and 0xFF) < 0xF8 || (pixel and 0xFF) < 0xF8) continue
                white++
                val dx = kotlin.math.abs(x + 0.5f - cx)
                val dy = y + 0.5f - cy
                val half = if (dy <= 0) kotlin.math.sqrt(maxOf(0f, radius * radius - dy * dy))
                    else side.minByOrNull { kotlin.math.abs(it.first - dy) }!!.second
                assertTrue("$text at $x,$y: ${"%.1f".format(dx)} of ${"%.1f".format(half)} px", dx < half - outline)
            }
            assertTrue("$text drawn", white > 50)
        }
    }

    /** The white under the figure, which ends a few pixels below the head's centre, is the bolt. */
    @Test fun `a bolt is drawn under the figure`() {
        val scale = 2f
        for (text in listOf("49", "100", "9")) {
            val drop = ArrivalBattery.bitmap(text, scale, 49)
            val cy = drop.height - ArrivalBattery.ROOM * scale - ArrivalBattery.HEAD * scale * 13f / 7f
            var white = 0
            for (y in (cy + 6 * scale).toInt() until drop.height) for (x in 0 until drop.width) {
                val pixel = drop.getPixel(x, y)
                if ((pixel shr 16 and 0xFF) >= 0xF8 && (pixel shr 8 and 0xFF) >= 0xF8 && (pixel and 0xFF) >= 0xF8) white++
            }
            assertTrue("$text: $white white pixels under the figure", white > 40)
        }
    }

    /** Same colour give or take the text's soft shadow and anti-aliasing. */
    private fun assertClose(expected: Int, actual: Int) {
        for (shift in listOf(16, 8, 0)) {
            val e = expected shr shift and 0xFF
            val a = actual shr shift and 0xFF
            assertTrue("expected ${Integer.toHexString(expected)}, was ${Integer.toHexString(actual)}", kotlin.math.abs(e - a) <= 12)
        }
    }
}
