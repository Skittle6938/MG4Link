package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.vehicle.TrueSoc.Refusal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** MG4Dash's True SOC key as MG4Link reads it, and the conversion (plan shared by both apps, 17 Dec 2026). */
class TrueSocTest {

    companion object {
        /** More energy per % at the top, where the voltage is higher: a 64 kWh pack's kind of table. */
        val CURVED = listOf(0.0, 4.6, 9.3, 14.0, 18.7, 23.4, 28.2, 33.0, 37.8, 42.7, 47.6, 52.5, 57.5, 62.5, 67.5, 72.6, 77.7,
            82.8, 88.0, 93.2, 100.0)

        /** The key as MG4Dash writes it: [points] with one decimal and a point, whatever the language. */
        fun key(points: List<Double>, state: String = "on", version: Int = 1, locale: Locale = Locale.ROOT) =
            "$version;$state;" + points.joinToString(",") { String.format(locale, "%.1f", it) }
    }

    private val identity = (0..20).map { it * 5.0 }

    private fun refusal(value: String?): Refusal? = TrueSoc.parse(value).also {
        assertEquals(value, it.refusal == null, it.table != null)
    }.refusal

    @Before fun setUp() = TrueSoc.forget()

    @After fun tearDown() = TrueSoc.forget()

    @Test fun `the key's name and format are the contract`() {
        assertEquals("mg4_true_soc", Mg4DashContract.GLOBAL_TRUE_SOC)
        val written = "1;on;0.0,4.6,9.3,14.0,18.7,23.4,28.2,33.0,37.8,42.7,47.6,52.5,57.5,62.5,67.5,72.6,77.7,82.8,88.0,93.2,100.0"
        assertEquals(written, key(CURVED))
        val table = TrueSoc.parse(written).table!!
        assertEquals(written, table.raw)
        assertEquals(written.removePrefix("1;on;"), table.toString())
        for (i in 0 until TrueSoc.POINTS) assertEquals(CURVED[i], table.point(i), 1e-12)
    }

    @Test fun `anything but a table of version 1 turned on leaves the car's percent`() {
        for (value in listOf(null, "", "   ")) assertEquals(value, Refusal.ABSENT, refusal(value))
        assertEquals(Refusal.OFF, refusal(key(CURVED, state = "off")))
        assertEquals(Refusal.VERSION, refusal(key(CURVED, version = 2)))
        // Another version may say anything after its number.
        assertEquals(Refusal.VERSION, refusal("2;a new format"))
        for (value in listOf("on;" + key(CURVED).substringAfter("on;"), "x;on;0.0,100.0", "1", "1;on", "1;yes;0.0", "1;on;0.0;100.0",
            key(CURVED) + ";more")) {
            assertEquals(value, Refusal.UNREADABLE, refusal(value))
        }
    }

    @Test fun `a table of the wrong size, not rising or not from 0 to 100 is refused`() {
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED.drop(1))))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED + 100.0)))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED.toMutableList().also { it[5] = 30.0 })))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED.toMutableList().also { it[0] = 0.5 })))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED.toMutableList().also { it[20] = 99.9 })))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED).replace("47.6", "abc")))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED).replace("47.6", "NaN")))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED).replace("47.6", "")))
        assertEquals(Refusal.UNREADABLE, refusal(key(CURVED).replace("93.2", "101.0")))
    }

    @Test fun `numbers written with a decimal comma are refused`() {
        val french = key(CURVED, locale = Locale.FRANCE)
        assertTrue(french, french.contains("4,6"))
        assertEquals(Refusal.UNREADABLE, refusal(french))
    }

    @Test fun `two equal points, spaces and capitals are read`() {
        assertNotNull(TrueSoc.parse(key(CURVED.toMutableList().also { it[2] = 4.6 })).table)
        assertNotNull(TrueSoc.parse(" 1 ; ON ; " + key(CURVED).substringAfter("on;").replace(",", " , ")).table)
        assertNotNull(TrueSoc.parse(key(identity)).table)
    }

    @Test fun `the car's percent goes through the table between its points`() {
        val same = TrueSoc.parse(key(identity)).table!!
        for (p in listOf(0.0, 0.1, 5.0, 56.3, 99.9, 100.0)) assertEquals(p, same.shown(p), 1e-9)
        val table = TrueSoc.parse(key(CURVED)).table!!
        assertEquals(0.0, table.shown(0.0), 1e-9)
        assertEquals(0.092, table.shown(0.1), 1e-9)
        assertEquals(47.6, table.shown(50.0), 1e-9)
        assertEquals(50.05, table.shown(52.5), 1e-9)
        assertEquals(99.864, table.shown(99.9), 1e-9)
        assertEquals(100.0, table.shown(100.0), 1e-9)
        // Out of range: the ends; not a number stays one.
        assertEquals(0.0, table.shown(-3.0), 1e-9)
        assertEquals(100.0, table.shown(104.0), 1e-9)
        assertTrue(table.shown(Double.NaN).isNaN())
        // Rising with the car's percent.
        val tenths = (0..1000).map { table.shown(it / 10.0) }
        assertTrue(tenths.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun `without a table, the percent shown is the car's`() {
        assertNull(TrueSoc.table)
        assertEquals(56.3, TrueSoc.shown(56.3), 1e-12)
    }

    @Test fun `a trip's scale changes much when the option turns, or a point moves by more than 2`() {
        val table = TrueSoc.parse(key(CURVED)).table!!
        fun moved(by: Double) = TrueSoc.parse(key(CURVED.toMutableList().also { it[10] += by })).table!!
        assertFalse(TrueSoc.changedMuch(null, null))
        assertTrue(TrueSoc.changedMuch(null, table))
        assertTrue(TrueSoc.changedMuch(table, null))
        assertFalse(TrueSoc.changedMuch(table, table))
        assertFalse(TrueSoc.changedMuch(table, moved(1.5)))
        assertFalse(TrueSoc.changedMuch(table, moved(-2.0)))
        assertTrue(TrueSoc.changedMuch(table, moved(2.5)))
        assertTrue(TrueSoc.changedMuch(table, moved(-2.5)))
    }
}
