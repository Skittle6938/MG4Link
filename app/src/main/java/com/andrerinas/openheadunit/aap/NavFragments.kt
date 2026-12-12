package com.andrerinas.openheadunit.aap

import java.io.ByteArrayOutputStream

/**
 * Puts back together the navigation channel's messages the phone cut in fragments. At protocol 7.0
 * the route (0x8009) with its polylines is larger than one frame. A continuation fragment has no
 * type of its own: its first two bytes are payload, and read as a type they could reach the control
 * path (00 07 reads as a channel open, which ends the session). Flags: bit 0 first, bit 1 last.
 */
internal class NavFragments(private val cap: Int = MAX_BYTES) {
    private var type = -1
    private val buffer = ByteArrayOutputStream()
    private var tooLarge = false

    /** True when [flags] mark a piece of a message cut in fragments, not a whole one. */
    fun isFragment(flags: Int): Boolean = flags and WHOLE != WHOLE

    /**
     * One fragment: the bytes of its payload in [data] from [from] to [to] (after the type for a
     * first fragment, from the start for the others). Returns the message's type and whole payload
     * once its last fragment arrived; null before, and for pieces whose start was never seen.
     */
    fun onFragment(flags: Int, type: Int, data: ByteArray, from: Int, to: Int): Pair<Int, ByteArray>? {
        val length = (to - from).coerceAtLeast(0)
        if (flags and FIRST != 0) {
            buffer.reset()
            this.type = type
            tooLarge = false
        } else if (this.type < 0) {
            return null
        }
        if (!tooLarge) {
            if (buffer.size() + length > cap) {
                tooLarge = true
                buffer.reset()
            } else {
                buffer.write(data, from, length)
            }
        }
        if (flags and LAST == 0) return null
        val done = this.type
        this.type = -1
        if (tooLarge) {
            tooLarge = false
            return null
        }
        return done to buffer.toByteArray().also { buffer.reset() }
    }

    companion object {
        const val FIRST = 0x01
        const val LAST = 0x02
        private const val WHOLE = FIRST or LAST
        /** Far above a long route's size; anything larger is dropped rather than kept in memory. */
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
