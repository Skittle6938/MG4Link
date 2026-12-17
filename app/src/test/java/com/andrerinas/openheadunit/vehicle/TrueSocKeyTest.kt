package com.andrerinas.openheadunit.vehicle

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.vehicle.TrueSoc.Refusal
import com.andrerinas.openheadunit.vehicle.TrueSocTest.Companion.CURVED
import com.andrerinas.openheadunit.vehicle.TrueSocTest.Companion.key
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** MG4Dash's True SOC applies only with MG4Dash installed and enabled, and follows its key. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class TrueSocKeyTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun put(value: String?) {
        Settings.Global.putString(context.contentResolver, Mg4DashContract.GLOBAL_TRUE_SOC, value)
    }

    private fun installDash(enabled: Boolean) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = Mg4DashContract.MG4DASH_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = Mg4DashContract.MG4DASH_PACKAGE
                this.enabled = enabled
            }
        })
    }

    @Before fun setUp() {
        TrueSoc.forget()
        put(null)
    }

    @After fun tearDown() = TrueSoc.forget()

    @Test fun `without MG4Dash the table does not apply`() {
        put(key(CURVED))
        assertFalse(TrueSoc.refresh(context))
        assertNull(TrueSoc.table)
        assertEquals(Refusal.NO_DASH, TrueSoc.refusal)
        assertEquals(50.0, TrueSoc.shown(50.0), 1e-12)
    }

    @Test fun `with MG4Dash disabled the table does not apply`() {
        installDash(enabled = false)
        put(key(CURVED))
        assertFalse(TrueSoc.refresh(context))
        assertNull(TrueSoc.table)
        assertEquals(Refusal.NO_DASH, TrueSoc.refusal)
    }

    @Test fun `with MG4Dash, its table applies while on, and the car's percent otherwise`() {
        installDash(enabled = true)
        assertFalse(TrueSoc.refresh(context))
        assertEquals(Refusal.ABSENT, TrueSoc.refusal)
        put(key(CURVED))
        assertTrue(TrueSoc.refresh(context))
        assertNotNull(TrueSoc.table)
        assertNull(TrueSoc.refusal)
        assertEquals(47.6, TrueSoc.shown(50.0), 1e-9)
        assertTrue(TrueSoc.describe(), TrueSoc.describe().startsWith("on: 0.0,4.6,"))
        // The same value again: nothing changed.
        assertFalse(TrueSoc.refresh(context))
        put(key(CURVED, state = "off"))
        assertTrue(TrueSoc.refresh(context))
        assertNull(TrueSoc.table)
        assertEquals(Refusal.OFF, TrueSoc.refusal)
        assertEquals(50.0, TrueSoc.shown(50.0), 1e-12)
        assertEquals("off, car % (off)", TrueSoc.describe())
        for ((value, why) in listOf("2;on;x" to Refusal.VERSION, "1;on;0.0,100.0" to Refusal.UNREADABLE, null to Refusal.ABSENT)) {
            put(value)
            assertFalse(TrueSoc.refresh(context))
            assertEquals(value, why, TrueSoc.refusal)
        }
    }

    @Test fun `the same value read again keeps its table, a trip comparing it by identity`() {
        installDash(enabled = true)
        put(key(CURVED))
        assertTrue(TrueSoc.refresh(context))
        val first = TrueSoc.table
        assertFalse(TrueSoc.refresh(context))
        assertSame(first, TrueSoc.table)
        put(key(CURVED.toMutableList().also { it[10] += 0.5 }))
        assertTrue(TrueSoc.refresh(context))
        assertNotSame(first, TrueSoc.table)
    }

    @Test fun `MG4Dash missing for a moment keeps its table, disabled drops it at once`() {
        installDash(enabled = true)
        put(key(CURVED))
        assertTrue(TrueSoc.refresh(context))
        val table = TrueSoc.table
        // Being updated: missing a moment, the table stays.
        shadowOf(context.packageManager).removePackage(Mg4DashContract.MG4DASH_PACKAGE)
        assertFalse(TrueSoc.refresh(context))
        ShadowSystemClock.advanceBy(Duration.ofMillis(TrueSoc.DASH_GONE_MS - 60_000L))
        assertFalse(TrueSoc.refresh(context))
        assertSame(table, TrueSoc.table)
        // Back in time: still the same table.
        installDash(enabled = true)
        assertFalse(TrueSoc.refresh(context))
        assertSame(table, TrueSoc.table)
        // Gone for good: the car's percent once the time is over, counted from when it went.
        shadowOf(context.packageManager).removePackage(Mg4DashContract.MG4DASH_PACKAGE)
        assertFalse(TrueSoc.refresh(context))
        ShadowSystemClock.advanceBy(Duration.ofMillis(TrueSoc.DASH_GONE_MS))
        assertTrue(TrueSoc.refresh(context))
        assertNull(TrueSoc.table)
        assertEquals(Refusal.NO_DASH, TrueSoc.refusal)
        // Disabled, read without an error: dropped at once.
        installDash(enabled = true)
        assertTrue(TrueSoc.refresh(context))
        installDash(enabled = false)
        assertTrue(TrueSoc.refresh(context))
        assertNull(TrueSoc.table)
        assertEquals(Refusal.NO_DASH, TrueSoc.refusal)
    }

    @Test fun `followed, a new value applies when the key changes`() {
        installDash(enabled = true)
        TrueSoc.watch(context)
        assertNull(TrueSoc.table)
        put(key(CURVED))
        context.contentResolver.notifyChange(Settings.Global.getUriFor(Mg4DashContract.GLOBAL_TRUE_SOC), null)
        assertEquals(47.6, TrueSoc.shown(50.0), 1e-9)
        put(null)
        context.contentResolver.notifyChange(Settings.Global.getUriFor(Mg4DashContract.GLOBAL_TRUE_SOC), null)
        assertNull(TrueSoc.table)
    }
}
