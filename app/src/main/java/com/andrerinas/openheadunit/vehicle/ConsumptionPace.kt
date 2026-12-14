package com.andrerinas.openheadunit.vehicle

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The driver's pace on fast roads against Google's, from the time to arrival Maps sends with its
 * guidance (study of 13 Dec 2026, A.6): over the last [WINDOW_S] of driving at [FAST_KMH] or more,
 * how much faster the time left fell than the clock. Maps works the air drag out with Google's
 * speeds, so a driver at 130 where Google expects 120 uses more than forecast: the air term sent is
 * scaled by the pace squared against the driver's usual one ([correction]), at most every
 * [CHANGE_MS] and only past a dead zone, so that Maps does not recompute for nothing.
 *
 * Not thread-safe: one instance per caller thread ([ConsumptionLearning] locks around it).
 */
class ConsumptionPace {
    private class Step(val seconds: Double, val fallen: Double, val fine: Boolean)

    private val window = ArrayDeque<Step>()
    private var windowS = 0.0
    private var windowFallen = 0.0
    private var windowFine = 0
    private var lastAtMs = 0L
    private var lastLeftS = 0L
    private var lastLeftM = 0
    private var lastSpeed = 0f
    private var slowS = 0.0

    /** The air correction sent now: 1 for none. */
    var correction = 1.0
        private set
    private var changedAtMs = Long.MIN_VALUE / 2

    /** For the habit: pace² × s and s measured with a full window, since [drain]. */
    private var pace2S = 0.0
    private var paceS = 0.0

    /**
     * The pace over the window (1.08 = 8 % faster than Google), once it is full; none when the time
     * left only ever moved by whole minutes, too coarse to say.
     */
    fun pace(): Double? = if (windowS >= WINDOW_S - 0.5 && windowS > 0 && windowFine > 0) windowFallen / windowS else null

    /**
     * A reading: [speedKmh], and from the guidance the time ([leftS]) and distance ([leftM]) to the
     * next stop, both null without guidance. Returns true when [correction] changed. [habit] is the
     * driver's usual pace squared (0 = not known yet: no correction). [gap]: the guidance is still on
     * but its figures stopped coming (a tunnel, Maps in the background), rather than ended.
     */
    fun tick(nowMs: Long, speedKmh: Float?, leftS: Long?, leftM: Int?, habit: Double, apply: Boolean, gap: Boolean = false): Boolean {
        if (leftS == null || leftM == null || speedKmh == null) {
            // A short gap holds the correction, so that Maps does not get two new models for it;
            // the window starts again after it. Guidance that ended, or a long gap, takes it off.
            if (gap && lastAtMs != 0L && nowMs - lastAtMs <= GAP_HOLD_MS) return false
            val was = correction
            reset()
            return was != 1.0
        }
        if (lastAtMs == 0L) {
            remember(nowMs, leftS, leftM, speedKmh)
            return false
        }
        if (nowMs - lastAtMs < SAMPLE_MS) return false
        val dt = (nowMs - lastAtMs) / 1000.0
        val fallen = (lastLeftS - leftS).toDouble()
        val drivenKm = (lastSpeed + speedKmh) / 2.0 * dt / 3600.0
        val distanceKm = (lastLeftM - leftM) / 1000.0
        val wasFast = lastSpeed >= FAST_KMH && speedKmh >= FAST_KMH
        when {
            // A gap, a recomputed route or a jam announced: the window starts again.
            dt > MAX_GAP_S || abs(fallen - dt) > JUMP_S || abs(distanceKm - drivenKm) > JUMP_KM -> clearWindow()
            speedKmh < SLOW_KMH -> {
                slowS += dt
                if (slowS > SLOW_S) clearWindow()
            }
            else -> {
                slowS = 0.0
                if (wasFast) add(dt, fallen)
            }
        }
        remember(nowMs, leftS, leftM, speedKmh)
        if (!apply || habit <= 0.0) return setCorrection(1.0, nowMs, force = false)
        val pace = pace() ?: return false
        if (nowMs - changedAtMs < CHANGE_MS) return false
        val wanted = (pace * pace / habit).coerceIn(MIN_CORRECTION, MAX_CORRECTION)
        return setCorrection(if (abs(wanted - 1) > DEAD_ZONE) wanted else 1.0, nowMs, force = false)
    }

    private fun add(dt: Double, fallen: Double) {
        val fine = fallen != 0.0 && fallen % 60.0 != 0.0
        window.addLast(Step(dt, fallen, fine))
        windowS += dt
        windowFallen += fallen
        if (fine) windowFine++
        while (window.size > 1 && windowS - window.first().seconds >= WINDOW_S) {
            val old = window.removeFirst()
            windowS -= old.seconds
            windowFallen -= old.fallen
            if (old.fine) windowFine--
        }
        pace()?.let { p ->
            if (p.isFinite() && p > 0) {
                pace2S += p * p * dt
                paceS += dt
            }
        }
    }

    private fun setCorrection(value: Double, nowMs: Long, force: Boolean): Boolean {
        val rounded = (value * 100).roundToInt() / 100.0
        if (abs(rounded - correction) < 0.005) return false
        // A pace that hovers between two values does not make Maps recompute: only a real change does.
        if (rounded != 1.0 && correction != 1.0 && abs(rounded - correction) < CHANGE_STEP) return false
        if (!force && rounded != 1.0 && nowMs - changedAtMs < CHANGE_MS) return false
        correction = rounded
        changedAtMs = nowMs
        return true
    }

    private fun remember(nowMs: Long, leftS: Long, leftM: Int, speedKmh: Float) {
        lastAtMs = nowMs
        lastLeftS = leftS
        lastLeftM = leftM
        lastSpeed = speedKmh
    }

    private fun clearWindow() {
        window.clear()
        windowS = 0.0
        windowFallen = 0.0
        windowFine = 0
        slowS = 0.0
    }

    /** Guidance ended, or the learning was reset: no window, no correction. */
    fun reset() {
        clearWindow()
        lastAtMs = 0L
        correction = 1.0
        changedAtMs = Long.MIN_VALUE / 2
    }

    /** Pace² × s and s measured since the last call, for the trip's habit; zeroed. */
    fun drain(): Pair<Double, Double> = (pace2S to paceS).also { pace2S = 0.0; paceS = 0.0 }

    companion object {
        const val FAST_KMH = 90f
        const val SLOW_KMH = 60f
        const val SLOW_S = 60.0
        const val WINDOW_S = 600.0
        const val SAMPLE_MS = 5_000L
        const val MAX_GAP_S = 20.0
        const val JUMP_S = 60.0
        const val JUMP_KM = 1.0
        const val CHANGE_MS = 300_000L
        /** Guidance figures missing this long since the last ones: the correction comes off. */
        const val GAP_HOLD_MS = 120_000L
        /** 2 % in speed, about 4 % in its square. */
        const val DEAD_ZONE = 0.04
        /** The least change of a correction already sent. */
        const val CHANGE_STEP = 0.02
        const val MIN_CORRECTION = 0.7
        const val MAX_CORRECTION = 1.4

        /** The usual pace² moved toward a trip's: fast at first, then 3 % per trip of motorway. */
        const val HABIT_WEIGHT = 0.03
        /** A trip weighs in full for the habit from this much measured fast driving. */
        const val HABIT_FULL_S = 1_800.0
        /** Less than this measured, the trip says nothing of the habit. */
        const val HABIT_MIN_S = 300.0

        /** The new usual pace² after a trip with [pace2S] / [paceS] measured; [trips] before it. */
        fun habit(habit: Double, trips: Int, pace2S: Double, paceS: Double): Double {
            if (paceS < HABIT_MIN_S || !pace2S.isFinite()) return habit
            val trip = (pace2S / paceS).coerceIn(MIN_CORRECTION * MIN_CORRECTION, MAX_CORRECTION * MAX_CORRECTION)
            if (habit <= 0.0) return trip
            val weight = maxOf(HABIT_WEIGHT, 1.0 / (trips + 1)) * (paceS / HABIT_FULL_S).coerceAtMost(1.0)
            return habit + weight * (trip - habit)
        }
    }
}
