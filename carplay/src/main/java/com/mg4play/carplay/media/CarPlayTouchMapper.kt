/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0).
 */
package com.mg4play.carplay.media

import android.view.MotionEvent
import com.mg4play.carplay.protocol.airplay.AirPlayContact

/**
 * Converts Android MotionEvents into normalized CarPlay touch contacts.
 *
 * Maintains a gesture-scoped `pointerId -> HID slot (0|1)` table so lifting finger 0 in a
 * 2-finger gesture never shifts finger 1 into slot 0 (preventing finger teleportation).
 */
object CarPlayTouchMapper {
    private const val MAX_CONTACTS = 2
    private const val UNASSIGNED = -1

    private val slotToPointerId = IntArray(MAX_CONTACTS) { UNASSIGNED }

    @Synchronized
    fun contacts(event: MotionEvent, viewWidth: Int, viewHeight: Int): List<AirPlayContact> {
        val width = viewWidth.coerceAtLeast(1)
        val height = viewHeight.coerceAtLeast(1)
        val action = event.actionMasked
        val pointerCount = event.pointerCount

        if (action == MotionEvent.ACTION_DOWN) {
            slotToPointerId.fill(UNASSIGNED)
        }

        // Evict any slot whose pointer ID is no longer present in this MotionEvent.
        for (slot in 0 until MAX_CONTACTS) {
            val pid = slotToPointerId[slot]
            if (pid != UNASSIGNED && event.findPointerIndex(pid) < 0) {
                slotToPointerId[slot] = UNASSIGNED
            }
        }

        // Assign any active pointer IDs without a slot to the first free slot.
        for (index in 0 until pointerCount) {
            val pid = event.getPointerId(index)
            if (slotOf(pid) >= 0) continue
            val freeSlot = slotOf(UNASSIGNED)
            if (freeSlot < 0) break
            slotToPointerId[freeSlot] = pid
        }

        val liftedPointerId = if (
            action == MotionEvent.ACTION_POINTER_UP &&
            event.actionIndex in 0 until pointerCount
        ) {
            event.getPointerId(event.actionIndex)
        } else {
            UNASSIGNED
        }
        val allUp = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL

        val contacts = ArrayList<AirPlayContact>(MAX_CONTACTS)
        for (slot in 0 until MAX_CONTACTS) {
            val pid = slotToPointerId[slot]
            if (pid == UNASSIGNED) continue
            val index = event.findPointerIndex(pid)
            if (index < 0) continue
            contacts.add(
                AirPlayContact(
                    id = slot,
                    x = (event.getX(index).toDouble() / width).coerceIn(0.0, 1.0),
                    y = (event.getY(index).toDouble() / height).coerceIn(0.0, 1.0),
                    down = !allUp && pid != liftedPointerId,
                ),
            )
        }

        if (allUp) {
            slotToPointerId.fill(UNASSIGNED)
        } else if (liftedPointerId != UNASSIGNED) {
            val liftedSlot = slotOf(liftedPointerId)
            if (liftedSlot >= 0) slotToPointerId[liftedSlot] = UNASSIGNED
        }

        return contacts
    }

    @Synchronized
    internal fun resetForTests() {
        slotToPointerId.fill(UNASSIGNED)
    }

    private fun slotOf(pointerId: Int): Int {
        for (slot in 0 until MAX_CONTACTS) {
            if (slotToPointerId[slot] == pointerId) return slot
        }
        return -1
    }
}
