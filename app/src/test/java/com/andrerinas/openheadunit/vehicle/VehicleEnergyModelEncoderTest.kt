package com.andrerinas.openheadunit.vehicle

import com.google.protobuf.CodedInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleEnergyModelEncoderTest {
    /** Field 4 of the model: its charging curve's (energy Wh, power W) points. */
    private fun curve(bytes: ByteArray): List<Pair<Long, Long>> {
        val points = mutableListOf<Pair<Long, Long>>()
        val model = CodedInputStream.newInstance(bytes)
        while (true) {
            val tag = model.readTag()
            if (tag == 0) break
            if (tag ushr 3 != 4) {
                model.skipField(tag)
                continue
            }
            val curve = CodedInputStream.newInstance(model.readByteArray())
            while (curve.readTag() != 0) {
                val point = CodedInputStream.newInstance(curve.readByteArray())
                var wh = -1L
                var w = -1L
                while (true) {
                    val t = point.readTag()
                    if (t == 0) break
                    when (t ushr 3) {
                        1 -> wh = point.readUInt64()
                        2 -> w = point.readUInt64()
                        else -> point.skipField(t)
                    }
                }
                points += wh to w
            }
        }
        return points
    }

    /**
     * MG4Dash's True SOC (plan of 17 Dec 2026): Maps' energy is in its scale, so each power of the
     * car's curve goes at the energy the car's % has in it.
     */
    @Test
    fun chargingCurve_followsTheTrueSoc() {
        val variant = Mg4Variant.LONG_RANGE
        fun encoded(table: TrueSoc.Table?) = curve(VehicleEnergyModelEncoder.encode(VehicleEnergyModelEncoder.Snapshot(
            capacityWh = 61_000, currentWh = 30_000, rangeMeters = 200_000, variant = variant, trueSoc = table)))
        val powers = (5..100 step 5).map { variant.dcPowerW(it.toDouble()).toLong() }
        assertEquals((5..100 step 5).map { 61_000L * it / 100 }.zip(powers), encoded(null))
        val table = TrueSoc.parse(TrueSocTest.key(TrueSocTest.CURVED)).table!!
        val scaled = encoded(table)
        assertEquals((1..20).map { Math.round(61_000 * TrueSocTest.CURVED[it] / 100.0) }.zip(powers), scaled)
        assertEquals(2_806L, scaled.first().first)
        assertEquals(61_000L, scaled.last().first)
        // Two equal points: the second is left out, the curve still rising.
        val flat = encoded(TrueSoc.parse(TrueSocTest.key(TrueSocTest.CURVED.toMutableList().also { it[2] = 4.6 })).table!!)
        assertEquals(19, flat.size)
        assertTrue(flat.zipWithNext().all { (a, b) -> b.first > a.first })
        assertEquals(powers.drop(2), flat.drop(1).map { it.second })
    }
    @Test
    fun encode_producesNonEmptyProtobuf() {
        val bytes = VehicleEnergyModelEncoder.encode(
            VehicleEnergyModelEncoder.Snapshot(
                capacityWh = 61700,
                currentWh = 30850,
                rangeMeters = 200_000,
                batteryPercent = 50.0,
            ),
        )
        assertTrue(bytes.isNotEmpty())
        // Nested battery message starts at field 1 (tag 0x0a).
        assertTrue(bytes[0] == 0x0a.toByte())
    }

    @Test(expected = IllegalArgumentException::class)
    fun encode_rejectsZeroCapacity() {
        VehicleEnergyModelEncoder.encode(
            VehicleEnergyModelEncoder.Snapshot(0, 1, 1000),
        )
    }

    @Test
    fun fullPackShortRange_doesNotClaimInsaneWhPerKm() {
        // 61.7 kWh / 70 km would be ~881 Wh/km before clamp — must not pass through.
        val snap = VehicleEnergyModelEncoder.Snapshot(
            capacityWh = 61700,
            currentWh = 61700,
            rangeMeters = 70_000,
            batteryPercent = 100.0,
        )
        val whPerKm = VehicleEnergyModelEncoder.whPerKmForTest(snap)
        assertEquals(220f, whPerKm, 0.1f)
        // ~53 km at 220 Wh/km ≈ 11.7 kWh ≈ 19% of pack → arrival ~81%, not ~14%.
        val usedWh = whPerKm * 53f
        val arrivalPct = 100f * (1f - usedWh / 61700f)
        assertTrue("arrivalPct=$arrivalPct", arrivalPct > 70f)
    }

    @Test
    fun healthyRange_yieldsMg4LikeConsumption() {
        val snap = VehicleEnergyModelEncoder.Snapshot(
            capacityWh = 61700,
            currentWh = 61700,
            rangeMeters = 400_000,
            batteryPercent = 100.0,
        )
        val whPerKm = VehicleEnergyModelEncoder.whPerKmForTest(snap)
        assertEquals(154.25f, whPerKm, 1f)
        val force = VehicleEnergyModelEncoder.constantForceNForTest(snap)
        assertTrue("force=$force", force in 200f..900f)
    }
}
