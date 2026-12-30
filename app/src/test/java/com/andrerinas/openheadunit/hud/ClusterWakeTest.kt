package com.andrerinas.openheadunit.hud

import android.os.Looper
import android.os.SystemClock
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ClusterWakeTest {
    private val loop = shadowOf(Looper.getMainLooper())
    private val state = ClusterGuidanceCard.State(33, 2, 270, false, 450, "Exit", "Road", null, 210000, 7800, 31)
    private var checks = 0
    private val overlay = ClusterGuidanceOverlay(RuntimeEnvironment.getApplication()) { checks++; true }

    @Before fun startWithoutGuidance() {
        // Other navigation tests can publish a route into the same Robolectric sandbox.
        ClusterGuidance.clear()
    }

    @After fun cleanup() {
        overlay.close()
        loop.idle()
        ClusterGuidance.clear()
        ClusterYield.request(false)
    }

    @Test fun `idle overlay rechecks promptly once and respects another app holding the display`() {
        ClusterYield.request(true)
        overlay.start()
        loop.idle()
        assertEquals(1, checks)
        repeat(5) { ClusterGuidance.update(state) }
        loop.idle()
        assertEquals(2, checks)
        loop.idleFor(600, TimeUnit.MILLISECONDS)
        assertEquals(2, checks)
        loop.idleFor(1400, TimeUnit.MILLISECONDS)
        assertEquals(3, checks)
    }

    @Test fun `fresh guidance wakes the overlay after the previous route expires`() {
        ClusterYield.request(true)
        ClusterGuidance.update(state, SystemClock.elapsedRealtime() - ClusterGuidance.FRESH_MS - 1)
        overlay.start()
        loop.idle()
        ClusterGuidance.update(state)
        loop.idle()
        assertEquals(2, checks)
    }

    @Test fun `stop cancels the queued wake and a restart listens again`() {
        ClusterYield.request(true)
        overlay.start()
        loop.idle()
        overlay.stop()
        ClusterGuidance.update(state)
        loop.idleFor(3, TimeUnit.SECONDS)
        assertEquals(1, checks)
        ClusterGuidance.clear()
        overlay.start()
        loop.idle()
        ClusterGuidance.update(state)
        loop.idle()
        assertEquals(3, checks)
        overlay.close()
        loop.idle()
        ClusterGuidance.update(state)
        loop.idleFor(3, TimeUnit.SECONDS)
        assertEquals(3, checks)
    }
}
