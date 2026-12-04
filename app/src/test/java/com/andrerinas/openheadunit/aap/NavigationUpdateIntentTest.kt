package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.contract.NavigationUpdateIntent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #92: the battery MG4Link estimates at the next stop goes to other apps with the guidance. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class NavigationUpdateIntentTest {

    private fun battery(percent: Int?): Int =
        NavigationUpdateIntent(1_000, 60, "Road", 0, "Turn", arrivalBatteryPercent = percent)
            .getIntExtra(NavigationUpdateIntent.EXTRA_ARRIVAL_BATTERY_PERCENT, -2)

    @Test fun `the battery at arrival is sent, -1 without a figure`() {
        assertEquals("arrival_battery_percent", NavigationUpdateIntent.EXTRA_ARRIVAL_BATTERY_PERCENT)
        assertEquals(23, battery(23))
        assertEquals(0, battery(0))
        assertEquals(-1, battery(null))
        assertEquals(-1, battery(101))
    }
}
