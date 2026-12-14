package com.andrerinas.openheadunit.vehicle

import kotlin.math.abs
import kotlin.math.max

/**
 * DiAuto's own energy model for Google Maps (experimental, Settings > Car).
 *
 * Instead of one constant force taken from the car's range, Maps gets how the car resists moving,
 * F(v) = A + C·v², with A raised in the cold, plus the climate and electronics power by outside
 * temperature. Google's servers then work out the energy of each stretch of the route themselves,
 * with the speed they expect there (traffic included) and the climb.
 *
 * Figures: A = mass in running order × g × 0.0102; under 20 °C, A is divided by the cold factor of
 * the automobile-propre simulator, max(0.55, 0.72 + 0.0187 · (T − 5)). C = ½ · 1.225 · Cd 0.287
 * (MG's figure) · 2.36 m² ≈ 0.415 at 20 °C for every MG4, the body being the same, scaled by the air
 * density at the outside temperature. With Cd 0.27 and no density, two cold motorway trips of a
 * 64 kWh car used 13 % and 3.5 % more than the model, most of it above 100 km/h (#19).
 * 2.2.5-beta24 to 2.2.6 tried 0.011, fitted on MG4Link's own model of four trips; but Maps' servers
 * work the energy out themselves, so only Maps' arrival % against the real one can calibrate this.
 * 2.2.7-beta16: A and C raised 2 % (0.0095 to 0.0097, 0.415 to 0.424): on long trips (30 km or
 * more) the energy the battery really gave was 2 % above the model (#14).
 * 2.2.8: A and C raised 5 % (0.0097 to 0.0102, 0.424 to 0.445). Six trips by another MG4 since
 * 2.2.7-beta19 had Maps a little optimistic (forecast ÷ real 0.96 on average, 0.89 in rain and
 * wind); a slightly pessimistic forecast is better than an optimistic one (#14).
 * 2.3.1-beta3: above 20 °C, A falls 0.8 % per °C up to 35 °C, the temperature coefficient of the
 * tyre rolling resistance standard (ISO 28580), and the A/C rows of the climate table only count
 * while the A/C itself is on, not for the fan alone. On the first hot trip recorded (#14: 125 km
 * at 29 to 35 °C in a 51 kWh car) the battery gave 15 % less than the model, 138 Wh/km around
 * 100 km/h for 169; the trip does not say whether its A/C was cooling.
 */
object Mg4MapsEnergyModel {

    /** Air at 20 °C, N/(m/s)². */
    const val C = 0.445f

    /** Air density relative to 20 °C (ideal gas): +7 % at 0 °C, −3 % at 30 °C; 1 when unknown. */
    fun airDensityFactor(tempC: Float?): Float =
        if (tempC == null) 1f else 293.15f / (273.15f + tempC.coerceIn(-40f, 50f))

    /** Air drag coefficient at [tempC]. */
    fun c(tempC: Float?): Float = C * airDensityFactor(tempC)
    /** Battery to wheels, for the model's battery energy and for what Maps is sent. */
    const val DRIVETRAIN = 0.88f

    /** Rolling resistance coefficient, also written in each recorded trip. */
    const val ROLLING = 0.0102f

    /**
     * The model without the +5 % of 2.2.8: what the consumption learning corrects, with its own
     * safety margin on top ([Learned.margin]).
     */
    const val ROLLING_BASE = 0.0097f
    const val C_BASE = 0.424f
    private const val G = 9.81f

    /** Electronics, 12 V and ventilation: what is left with the climate off. */
    const val ELECTRONICS_W = 400

    /** Climate (heating or A/C) and electronics, W, by outside temperature (starting values). */
    val AUX_W: List<Pair<Float, Int>> = listOf(
        -10f to 2_500, 0f to 1_800, 10f to 900, 20f to 400, 30f to 800, 35f to 1_200,
    )

    /** The same with a heat pump: heating divided by an estimated COP of 1.5 / 2 / 2.5, A/C unchanged. */
    val AUX_HEAT_PUMP_W: List<Pair<Float, Int>> = listOf(
        -10f to 1_800, 0f to 1_100, 10f to 600, 20f to 400, 30f to 800, 35f to 1_200,
    )

    /** Standard and Comfort heat with a resistance, the others with a heat pump. */
    fun hasHeatPump(variant: Mg4Variant): Boolean =
        variant != Mg4Variant.STANDARD && variant != Mg4Variant.COMFORT

    /** The outside temperature sent is held until it moves this much, so Maps does not re-route for nothing. */
    const val TEMP_HYSTERESIS_C = 3f

    /** Kerb weight + 75 kg driver; the XPower is taken as a Luxury (within 15 N). */
    fun massKg(variant: Mg4Variant): Int = when (variant) {
        Mg4Variant.STANDARD -> 1_710
        Mg4Variant.LONG_RANGE -> 1_747
        Mg4Variant.COMFORT -> 1_723
        Mg4Variant.EXTENDED_RANGE -> 1_823
    }

    fun coldFactor(tempC: Float): Float =
        if (tempC >= 20f) 1f else max(0.55f, 0.72f + 0.0187f * (tempC - 5f)).coerceAtMost(1f)

    /** Share of the rolling resistance that warm tyres lose per °C above [NEUTRAL_C] (ISO 28580). */
    const val WARM_ROLLING_PER_C = 0.008f

    /** Above this, the rolling resistance no longer falls. */
    const val WARM_MAX_C = 35f

    /** Where neither the cold surcharge nor the warm relief applies, and where the A/C rows start. */
    private const val NEUTRAL_C = 20f

    /** What is left of the rolling resistance on warm tyres: 1 up to 20 °C, 0.92 at 30 °C, 0.88 from 35 °C. */
    fun warmFactor(tempC: Float): Float =
        1f - WARM_ROLLING_PER_C * (tempC.coerceIn(NEUTRAL_C, WARM_MAX_C) - NEUTRAL_C)

    /** Rolling resistance, N, with the cold surcharge and the warm relief; 20 °C when the temperature is unknown. */
    fun a(variant: Mg4Variant, tempC: Float?): Float {
        val t = tempC ?: NEUTRAL_C
        return massKg(variant) * G * ROLLING / coldFactor(t) * warmFactor(t)
    }

    /** The table with the A/C off: nothing cools, so the rows above 20 °C keep the electronics only. */
    private fun withoutCooling(rows: List<Pair<Float, Int>>): List<Pair<Float, Int>> =
        rows.map { (t, w) -> if (t > NEUTRAL_C) t to ELECTRONICS_W else t to w }

    data class Model(
        val a: Float,
        val c: Float,
        /** Sent as the outside temperature; null = not sent. */
        val tempC: Float?,
        /** Climate switched on; null = unreadable. */
        val climateOn: Boolean?,
        /** (outside °C, W) rows for Maps' auxiliary power table. */
        val aux: List<Pair<Float, Int>>,
        /** A/C switched on; null = unreadable, taken as on. */
        val acOn: Boolean? = null,
    )

    /**
     * Test values, to see on the road what Maps really takes into account. Set over adb only
     * ([MapsModelTestReceiver]) and kept in memory: a restart of DiAuto clears them.
     */
    data class TestOverrides(
        val auxW: Int? = null,
        val aScale: Float = 1f,
        val cScale: Float = 1f,
        val tempC: Float? = null,
        val climateOn: Boolean? = null,
        val acOn: Boolean? = null,
    ) {
        val active: Boolean get() = this != TestOverrides()
    }

    @Volatile var test = TestOverrides()

    /**
     * The consumption learning's corrections (ConsumptionLearning): multipliers of the rolling
     * force, of its cold surcharge, of the air drag, of the heating and A/C rows of the climate
     * table, the safety [margin] (0.02 = 2 %) on all of them, and the [live] correction of the air
     * drag for the driver's pace of the moment. Applied to the model without its +5 %. The start
     * reserve's multiplier, margin included ([reserve]), is applied by the energy reporter.
     */
    data class Learned(
        val rolling: Float = 1f,
        val cold: Float = 1f,
        val air: Float = 1f,
        val heat: Float = 1f,
        val cool: Float = 1f,
        val margin: Float = 0f,
        val live: Float = 1f,
        val reserve: Float = 1f,
    )

    /** The table's power at [tempC], linear between rows as Maps reads it, the ends held. */
    fun rowAt(rows: List<Pair<Float, Int>>, tempC: Float): Float {
        if (tempC <= rows.first().first) return rows.first().second.toFloat()
        if (tempC >= rows.last().first) return rows.last().second.toFloat()
        for (i in 0 until rows.size - 1) {
            val (t0, w0) = rows[i]
            val (t1, w1) = rows[i + 1]
            if (tempC <= t1) return w0 + (w1 - w0) * (tempC - t0) / (t1 - t0)
        }
        return rows.last().second.toFloat()
    }

    /**
     * The heating and the A/C power of the base table above the electronics at [tempC], W, as the
     * model sends it with [climateOn] and [acOn] (unreadable taken as on): what the consumption
     * learning's heating and A/C corrections scale.
     */
    fun climateExtraW(variant: Mg4Variant, tempC: Float?, climateOn: Boolean?, acOn: Boolean?): Pair<Float, Float> {
        val t = tempC?.takeUnless { it.isNaN() } ?: return 0f to 0f
        if (climateOn == false) return 0f to 0f
        val extra = (rowAt(if (hasHeatPump(variant)) AUX_HEAT_PUMP_W else AUX_W, t) - ELECTRONICS_W).coerceAtLeast(0f)
        return when {
            t < NEUTRAL_C -> extra to 0f
            t > NEUTRAL_C && acOn != false -> 0f to extra
            else -> 0f to 0f
        }
    }

    fun build(
        variant: Mg4Variant, tempC: Float?, climateOn: Boolean?, test: TestOverrides = this.test, acOn: Boolean? = null,
        learned: Learned? = null,
    ): Model {
        // NaN is no temperature: every figure from the model would be NaN and the arrival estimate
        // would throw. The car's readers keep it to -40 to 60 °C; the model no longer relies on it.
        val temp = test.tempC?.takeUnless { it.isNaN() } ?: tempC?.takeUnless { it.isNaN() }
        val climate = test.climateOn ?: climateOn
        // Heating does not need the A/C; cooling does. Unreadable is taken as on, as before.
        val ac = test.acOn ?: acOn
        // Test values always win: nothing learned is sent while they are on.
        if (learned != null && !test.active) return learnedModel(variant, temp, climate, ac, learned)
        val rows = if (hasHeatPump(variant)) AUX_HEAT_PUMP_W else AUX_W
        val aux = when {
            test.auxW != null -> AUX_W.map { it.first to test.auxW }
            climate == false -> AUX_W.map { it.first to ELECTRONICS_W }
            ac == false -> withoutCooling(rows)
            else -> rows
        }
        return Model(a(variant, temp) * test.aScale, c(temp) * test.cScale, temp, climate, aux, ac)
    }

    /**
     * The model with the consumption learning's corrections: the base model (without the +5 %)
     * times each multiplier and the margin. The electronics' 400 W are never scaled.
     */
    private fun learnedModel(variant: Mg4Variant, temp: Float?, climate: Boolean?, ac: Boolean?, k: Learned): Model {
        val t = temp ?: NEUTRAL_C
        val margin = 1f + k.margin
        val surcharge = 1f / coldFactor(t) - 1f
        val a = massKg(variant) * G * ROLLING_BASE * warmFactor(t) * k.rolling * (1f + k.cold * surcharge) * margin
        val c = C_BASE * airDensityFactor(temp) * k.air * k.live * margin
        val rows = (if (hasHeatPump(variant)) AUX_HEAT_PUMP_W else AUX_W).map { (rowT, w) ->
            val factor = when {
                rowT < NEUTRAL_C -> k.heat * margin
                rowT > NEUTRAL_C -> k.cool * margin
                else -> 1f
            }
            rowT to Math.round(ELECTRONICS_W + (w - ELECTRONICS_W) * factor)
        }
        val aux = when {
            climate == false -> AUX_W.map { it.first to ELECTRONICS_W }
            ac == false -> withoutCooling(rows)
            else -> rows
        }
        return Model(a, c, temp, climate, aux, ac)
    }

    /** The temperature to send: [held] until [live] has moved [TEMP_HYSTERESIS_C] away from it. */
    fun heldTemp(held: Float?, live: Float?): Float? = when {
        live == null -> held
        held == null || abs(live - held) >= TEMP_HYSTERESIS_C -> live
        else -> held
    }
}
