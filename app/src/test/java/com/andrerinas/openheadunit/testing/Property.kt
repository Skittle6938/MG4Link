package com.andrerinas.openheadunit.testing

import java.util.Random

/**
 * Property tests without a library: [forAll] checks a statement on many inputs drawn from a seeded
 * random source, ends of ranges and awkward values included, and reports the first input it fails
 * on with its case number. The seed is fixed, so a failure replays exactly; the generators stay
 * close to real values, so a failing input reads without shrinking.
 */
object Property {
    const val CASES = 2_000
    const val SEED = 20_261_208L

    fun <T> forAll(gen: (Random) -> T, cases: Int = CASES, seed: Long = SEED, check: (T) -> Unit) {
        val random = Random(seed)
        for (case in 0 until cases) {
            val input = gen(random)
            try {
                check(input)
            } catch (e: Throwable) {
                throw AssertionError("Counterexample at case $case (seed $seed): ${show(input)}\n$e", e)
            }
        }
    }

    private fun show(input: Any?): String = when (input) {
        is ByteArray -> "${input.size} bytes"
        is FloatArray -> input.contentToString()
        is IntArray -> input.contentToString()
        else -> input.toString()
    }
}

/** An int in [range], one of its ends one time in ten. */
fun Random.intIn(range: IntRange): Int =
    if (nextInt(10) == 0) {
        if (nextBoolean()) range.first else range.last
    } else {
        range.first + (nextDouble() * (range.last.toLong() - range.first + 1)).toLong().toInt()
    }

/** A long in [range], one of its ends one time in ten. */
fun Random.longIn(range: LongRange): Long =
    if (nextInt(10) == 0) {
        if (nextBoolean()) range.first else range.last
    } else {
        range.first + (nextDouble() * (range.last - range.first).toDouble()).toLong()
    }

/** A float from [from] to [to], one of the ends one time in ten. */
fun Random.floatIn(from: Float, to: Float): Float =
    if (nextInt(10) == 0) {
        if (nextBoolean()) from else to
    } else {
        (from + nextFloat() * (to - from)).coerceIn(from, to)
    }

/** A double from [from] to [to], one of the ends one time in ten. */
fun Random.doubleIn(from: Double, to: Double): Double =
    if (nextInt(10) == 0) {
        if (nextBoolean()) from else to
    } else {
        (from + nextDouble() * (to - from)).coerceIn(from, to)
    }

/** Any float, the awkward ones often: NaN, the infinities, both zeros and the extremes. */
fun Random.anyFloat(): Float = when (nextInt(8)) {
    0 -> oneOf(listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -0f,
        Float.MAX_VALUE, -Float.MAX_VALUE, Float.MIN_VALUE))
    1 -> Float.fromBits(nextInt())
    else -> floatIn(-1_000f, 1_000f)
}

fun <T> Random.oneOf(items: List<T>): T = items[nextInt(items.size)]

/** [value], or null one time in [chance]. */
fun <T> Random.orNull(chance: Int = 10, value: () -> T): T? = if (nextInt(chance) == 0) null else value()

fun Random.bytes(maxSize: Int): ByteArray = ByteArray(intIn(0..maxSize)).also { nextBytes(it) }
