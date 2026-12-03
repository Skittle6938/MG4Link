package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.utils.NightModeManager.NightHold
import org.junit.Assert.assertEquals
import org.junit.Test

/** Day/night switches wait for the new value to hold, as MG4Dash does: no flicker under a bridge. */
class NightHoldTest {

    @Test fun `like the car, a lights change applies after 5 s`() {
        assertEquals(5_000L, NightHold.waitMs(Settings.NightMode.AUTO, lastEmitted = false, debounce = false))
        assertEquals(5_000L, NightHold.waitMs(Settings.NightMode.AUTO, lastEmitted = true, debounce = true))
    }

    @Test fun `the first value applies at once`() {
        assertEquals(0L, NightHold.waitMs(Settings.NightMode.AUTO, lastEmitted = null, debounce = false))
        assertEquals(0L, NightHold.waitMs(Settings.NightMode.LIGHT_SENSOR, lastEmitted = null, debounce = true))
    }

    @Test fun `the other modes keep their own wait`() {
        assertEquals(2_000L, NightHold.waitMs(Settings.NightMode.LIGHT_SENSOR, lastEmitted = false, debounce = true))
        assertEquals(0L, NightHold.waitMs(Settings.NightMode.CAR_SIGNAL, lastEmitted = false, debounce = false))
    }
}
