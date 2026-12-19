package com.andrerinas.openheadunit.connection

import android.app.Application
import android.content.pm.PackageInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #115: the car switches a USB phone to Android Auto mode first, MG4Link only if it did not. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CarUsbSwitchTest {
    private val context = RuntimeEnvironment.getApplication()

    @After fun clear() { CarUsbSwitch.serviceWatching = false }

    private fun carService() =
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = CarUsbSwitch.PACKAGE })

    @Test fun `the car goes first only when it can, and when MG4Link checks afterwards`() {
        CarUsbSwitch.serviceWatching = true
        assertFalse(CarUsbSwitch.goesFirst(context)) // a car or a phone without that service
        carService()
        assertTrue(CarUsbSwitch.goesFirst(context))
        CarUsbSwitch.serviceWatching = false // nobody would check later: MG4Link asks at once
        assertFalse(CarUsbSwitch.goesFirst(context))
    }

    @Test fun `the log says who switched the device`() {
        CarUsbSwitch.onNormalAttach(1_000)
        assertEquals("USB: normal mode left after 80 ms, MG4Link's request sent: no", CarUsbSwitch.onNormalDetach(1_080))
        assertEquals("USB: Android Auto mode 900 ms after normal mode, switched by the car or the device",
            CarUsbSwitch.onAccessoryAttach(1_980))

        CarUsbSwitch.onNormalAttach(10_000)
        CarUsbSwitch.onOwnRequest()
        assertEquals("USB: normal mode left after 2200 ms, MG4Link's request sent: yes", CarUsbSwitch.onNormalDetach(12_200))
        assertEquals("USB: Android Auto mode 1000 ms after normal mode, switched by MG4Link or the car",
            CarUsbSwitch.onAccessoryAttach(13_200))
    }

    @Test fun `nothing is logged for a device whose attach was not seen`() {
        assertNull(CarUsbSwitch.onNormalDetach(1_000))
        assertNull(CarUsbSwitch.onAccessoryAttach(2_000))
    }
}
