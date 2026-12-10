package com.andrerinas.openheadunit.vehicle

import kotlin.math.abs

/**
 * The battery told from the pack voltage at rest, the same rule as MG4 Dash's (shared plan of
 * 10 Dec 2026). The firmware does not tell the battery (SWI131 comes with 51 or 64 kWh, SWI68 and
 * SWI165 with 64 or 77), nor does the configuration byte 0x21704244 (ff on 64 kWh SWI68s), and the
 * measured capacity took two 64 kWh Luxury for 51 kWh (#22, #94). The resting voltage splits the
 * three batteries without overlap: LFP 51 kWh about 341 to 346 V between 37 and 78 %, NMC 64 kWh
 * 369.5 V at 14 % up to 433.5 V at 93 %, 77 kWh 16.5 to 18.4 V above the 64 at the same percent
 * (seen only between 75 and 80 %).
 */
object BatteryVoltage {

    /** What one reading says. */
    enum class Verdict { NONE, LFP_51, NMC, NMC_64, NMC_77 }

    val VOLTS = 300f..460f
    const val LFP_BELOW_V = 358f
    const val NMC_FROM_V = 364f
    const val NMC_MAX_AMPS = 30f
    /** The 51 is final: only near rest, as a cold NMC pack under 25 to 30 A could fall below 358 V. */
    const val LFP_MAX_AMPS = 10f
    const val SIZE_MAX_AMPS = 10f
    val GAP_64 = -8f..6f
    val GAP_77 = 11f..25f

    /** Values the car gives for "no value", left out of every reading. */
    private val INVALID = setOf(82.3f, 511.5f)
    val CHEMISTRY_PERCENT = 15f..90f
    val SIZE_PERCENT = 70f..85f

    /** 64 kWh pack at rest: percent to volts, from the shared readings. */
    private val CURVE_64 = listOf(
        14.4f to 369.5f, 31.5f to 376.0f, 38.8f to 378.5f, 45.7f to 380.5f, 52.8f to 384.8f,
        57.9f to 389.5f, 61.7f to 393.5f, 64.5f to 395.5f, 68.0f to 400.0f, 70.7f to 403.5f,
        74.8f to 408.5f, 78.1f to 412.0f, 79.9f to 414.3f, 89.5f to 424.8f, 93.3f to 433.5f,
    )

    /** Voltage of a resting 64 kWh pack at [percent] (linear between the points, flat beyond). */
    fun volts64(percent: Float): Float {
        if (percent <= CURVE_64.first().first) return CURVE_64.first().second
        if (percent >= CURVE_64.last().first) return CURVE_64.last().second
        val i = CURVE_64.indexOfLast { it.first <= percent }
        val (p0, v0) = CURVE_64[i]
        val (p1, v1) = CURVE_64[i + 1]
        return v0 + (v1 - v0) * (percent - p0) / (p1 - p0)
    }

    /**
     * One reading: battery [percent], pack [volts], pack [amps] (either sign) and whether a cable
     * is in ([plugged], the charge state is not 0). Nothing is said while charging, outside 300 to
     * 460 V, or when a value is missing, not finite or one of the car's invalid markers.
     */
    fun classify(percent: Float?, volts: Float?, amps: Float?, plugged: Boolean): Verdict {
        if (percent == null || volts == null || amps == null || plugged) return Verdict.NONE
        if (listOf(percent, volts, amps).any { !it.isFinite() || it in INVALID }) return Verdict.NONE
        if (volts !in VOLTS || percent !in CHEMISTRY_PERCENT) return Verdict.NONE
        val current = abs(amps)
        if (volts < LFP_BELOW_V) return if (current < LFP_MAX_AMPS) Verdict.LFP_51 else Verdict.NONE
        if (volts < NMC_FROM_V || current >= NMC_MAX_AMPS) return Verdict.NONE
        if (percent !in SIZE_PERCENT || current >= SIZE_MAX_AMPS) return Verdict.NMC
        val gap = volts - volts64(percent)
        return when (gap) {
            in GAP_64 -> Verdict.NMC_64
            in GAP_77 -> Verdict.NMC_77
            else -> Verdict.NMC
        }
    }

    /** Nameplate kWh of a verdict that names one, else null. */
    fun pack(verdict: Verdict): Int? = when (verdict) {
        Verdict.LFP_51 -> 51
        Verdict.NMC_64 -> 64
        Verdict.NMC_77 -> 77
        else -> null
    }

    /**
     * Readings agreed over time: a battery is retained after [AGREEING] readings that name it, at
     * least [SPACING_MS] apart. A reading naming another battery starts the count again; a reading
     * that names none changes nothing, except that an NMC reading also counts against the 51.
     */
    class Detector {
        private var candidate: Int? = null
        private var count = 0
        private var lastCountedAt = 0L
        private var nmcCount = 0
        private var lastNmcAt = 0L

        /** True once [AGREEING] spaced readings said NMC (64, 77 or size not known yet). */
        var nmcSeen = false
            private set

        /** Retained battery after this reading, or null while the readings do not agree yet. */
        fun reading(verdict: Verdict, now: Long): Int? {
            if (verdict == Verdict.NONE) return null
            if (verdict != Verdict.LFP_51 && !nmcSeen && (nmcCount == 0 || now - lastNmcAt >= SPACING_MS)) {
                nmcCount++
                lastNmcAt = now
                if (nmcCount >= AGREEING) nmcSeen = true
            }
            if (verdict == Verdict.LFP_51) nmcCount = 0
            val pack = pack(verdict)
            if (pack == null) {
                // NMC of unknown size: against a 51 only.
                if (candidate == 51) reset()
                return null
            }
            if (pack != candidate) {
                candidate = pack
                count = 1
                lastCountedAt = now
            } else if (now - lastCountedAt >= SPACING_MS) {
                count++
                lastCountedAt = now
            }
            val retained = candidate.takeIf { count >= AGREEING }
            // A decided 51 takes back an NMC seen before (regeneration in the cold, say).
            if (retained == 51) nmcSeen = false
            return retained
        }

        private fun reset() {
            candidate = null
            count = 0
        }
    }

    const val AGREEING = 3
    const val SPACING_MS = 20_000L
}
