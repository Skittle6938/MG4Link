package com.andrerinas.openheadunit.connection

import com.andrerinas.openheadunit.connection.UsbBounceGuard.Decision.PAUSED
import com.andrerinas.openheadunit.connection.UsbBounceGuard.Decision.PAUSE_STARTS
import com.andrerinas.openheadunit.connection.UsbBounceGuard.Decision.SWITCH
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #91: a USB device that keeps falling back out of Android Auto mode is left alone for a while. */
class UsbBounceGuardTest {

    private val adapter = "Android smartBox (VID: 2717 PID: FF40)"
    private val phone = "Google Pixel 8 (VID: 18D1 PID: 4EE1)"

    @After fun clear() = UsbBounceGuard.reset()

    @Test fun `three switches in a row, then the device is left alone for 5 min`() {
        // The adapter of #91 came back every 3 to 6 s.
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 0))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 5_000))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 10_000))
        assertEquals(PAUSE_STARTS, UsbBounceGuard.decide(adapter, 15_000))
        assertTrue(UsbBounceGuard.isPaused(adapter, 15_000))
        assertEquals(PAUSED, UsbBounceGuard.decide(adapter, 15_000 + UsbBounceGuard.PAUSE_MS - 1))
        // Then it gets three switches again.
        assertFalse(UsbBounceGuard.isPaused(adapter, 15_000 + UsbBounceGuard.PAUSE_MS))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 15_000 + UsbBounceGuard.PAUSE_MS))
    }

    @Test fun `the attach and the service asking together count as one switch`() {
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 0))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 54))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 5_000))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 5_300))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 10_000))
        assertEquals(PAUSE_STARTS, UsbBounceGuard.decide(adapter, 15_000))
    }

    @Test fun `switches a minute apart are not in a row`() {
        repeat(6) { assertEquals(SWITCH, UsbBounceGuard.decide(adapter, it * (UsbBounceGuard.ROW_GAP_MS + 1))) }
    }

    @Test fun `a session over USB or Connect touched gives every device its chance again`() {
        repeat(3) { UsbBounceGuard.decide(adapter, it * 5_000L) }
        UsbBounceGuard.onUsbSessionStarted()
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 15_000))
        repeat(3) { UsbBounceGuard.decide(adapter, 20_000L + it * 5_000L) }
        assertEquals(PAUSED, UsbBounceGuard.decide(adapter, 40_000))
        UsbBounceGuard.reset()
        assertFalse(UsbBounceGuard.isPaused(adapter, 40_000))
        assertEquals(SWITCH, UsbBounceGuard.decide(adapter, 40_000))
    }

    @Test fun `each device has its own count`() {
        repeat(3) { UsbBounceGuard.decide(adapter, it * 5_000L) }
        assertEquals(PAUSE_STARTS, UsbBounceGuard.decide(adapter, 15_000))
        assertEquals(SWITCH, UsbBounceGuard.decide(phone, 15_000))
        assertFalse(UsbBounceGuard.isPaused(phone, 15_000))
    }
}
