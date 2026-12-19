package com.andrerinas.openheadunit.hud

import android.app.Application
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #116: another app's cluster pages are not covered by MG4Link's windows. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ClusterYieldTest {
    @After fun reset() { ClusterYield.request(false, 0) }

    @Test fun `hidden until given back`() {
        assertFalse(ClusterYield.active(0))
        assertTrue(ClusterYield.request(true, 1_000))
        assertTrue(ClusterYield.active(1_000))
        assertTrue(ClusterYield.request(false, 2_000))
        assertFalse(ClusterYield.active(2_000))
    }

    @Test fun `a request ends by itself unless repeated`() {
        ClusterYield.request(true, 0)
        assertFalse(ClusterYield.request(true, 50_000))
        assertTrue(ClusterYield.active(109_999))
        assertFalse(ClusterYield.active(110_000))
    }

    @Test fun `the broadcast hides by default and gives back on request`() {
        val context = RuntimeEnvironment.getApplication()
        ClusterYield.receiver.onReceive(context, Intent("something.else"))
        assertFalse(ClusterYield.active())
        ClusterYield.receiver.onReceive(context, Intent(ClusterYield.ACTION))
        assertTrue(ClusterYield.active())
        ClusterYield.receiver.onReceive(context, Intent(ClusterYield.ACTION).putExtra(ClusterYield.EXTRA_HIDDEN, false))
        assertFalse(ClusterYield.active())
    }
}
