package com.andrerinas.openheadunit.utils

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import com.andrerinas.openheadunit.aap.Mg4DashContract
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.TimeUnit
import android.provider.Settings as SystemSettings

/** The map's day/night switch comes with MG4Dash's, the car's day/night skin standing for the lights. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NightModeDashSyncTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val sent = mutableListOf<Boolean>()
    private lateinit var manager: NightModeManager

    private fun lights(on: Boolean) =
        SystemSettings.System.putInt(context.contentResolver, NightModeManager.CAR_SKIN_KEY, if (on) 0 else 1)

    private fun dash(dark: Boolean) = SystemSettings.Global.putString(
        context.contentResolver, Mg4DashContract.GLOBAL_THEME, "0,0,${if (dark) 0 else 1},0,0,1,0,0,1")

    private fun pass(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

    private fun allowReceivers() = shadowOf(context as Application)
        .grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")

    private fun start(withDash: Boolean, enabled: Boolean = true, dark: Boolean = false) {
        if (withDash) {
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = Mg4DashContract.MG4DASH_PACKAGE
                applicationInfo = ApplicationInfo().apply {
                    packageName = Mg4DashContract.MG4DASH_PACKAGE
                    this.enabled = enabled
                }
            })
        }
        // Left behind by an MG4Dash removed or disabled since: must not count then.
        dash(dark)
        lights(on = false)
        allowReceivers()
        manager = NightModeManager(context, Settings(context).apply { nightMode = Settings.NightMode.AUTO }) { sent += it }
        manager.start()
        pass(0)
    }

    @Before fun clear() = sent.clear()
    @After fun stop() = manager.stop()

    @Test fun `the switch comes with MG4Dash's, not with the lights`() {
        start(withDash = true)
        lights(on = true)
        pass(9)
        assertEquals(listOf(false), sent)
        dash(dark = true)
        pass(0)
        assertEquals(listOf(false, true), sent)
        lights(on = false)
        pass(9)
        assertEquals(listOf(false, true), sent)
        dash(dark = false)
        pass(0)
        assertEquals(listOf(false, true, false), sent)
    }

    @Test fun `a theme fixed in MG4Dash is followed whatever the lights`() {
        start(withDash = true, dark = true)
        lights(on = true)
        pass(20)
        lights(on = false)
        pass(20)
        assertEquals(listOf(true), sent)
    }

    @Test fun `without MG4Dash the lights and their 5 s stay`() {
        start(withDash = false, dark = true)
        lightsDecide()
    }

    @Test fun `a disabled MG4Dash does not count`() {
        start(withDash = true, enabled = false, dark = true)
        lightsDecide()
    }

    private fun lightsDecide() {
        assertEquals(listOf(false), sent)
        lights(on = true)
        pass(4)
        assertEquals(listOf(false), sent)
        pass(5)
        assertEquals(listOf(false, true), sent)
    }
}
