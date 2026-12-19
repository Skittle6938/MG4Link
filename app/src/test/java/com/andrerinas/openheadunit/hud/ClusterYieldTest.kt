package com.andrerinas.openheadunit.hud

import android.app.Application
import android.content.Intent
import com.andrerinas.openheadunit.hud.ClusterYield.Page.MEDIA
import com.andrerinas.openheadunit.hud.ClusterYield.Page.NAVIGATION
import org.junit.After
import org.junit.Assert.assertEquals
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
    private val both = setOf(MEDIA, NAVIGATION)

    @After fun reset() { ClusterYield.request(false, both, 0) }

    private fun shown(nowMs: Long) = both.filterNot { ClusterYield.active(it, nowMs) }.toSet()

    private fun send(page: String?, hidden: Boolean? = null) =
        ClusterYield.receiver.onReceive(RuntimeEnvironment.getApplication(), Intent(ClusterYield.ACTION).apply {
            if (page != null) putExtra(ClusterYield.EXTRA_PAGE, page)
            if (hidden != null) putExtra(ClusterYield.EXTRA_HIDDEN, hidden)
        })

    @Test fun `hidden until given back`() {
        assertEquals(both, shown(0))
        assertTrue(ClusterYield.request(true, both, 1_000))
        assertEquals(emptySet<Any>(), shown(1_000))
        assertTrue(ClusterYield.request(false, both, 2_000))
        assertEquals(both, shown(2_000))
    }

    @Test fun `a request ends by itself unless repeated`() {
        ClusterYield.request(true, both, 0)
        assertFalse(ClusterYield.request(true, both, 50_000))
        assertEquals(emptySet<Any>(), shown(109_999))
        assertEquals(both, shown(110_000))
    }

    @Test fun `one page taken leaves the other, each with its own time`() {
        ClusterYield.request(true, setOf(MEDIA), 0)
        assertEquals(setOf(NAVIGATION), shown(0))
        ClusterYield.request(true, setOf(NAVIGATION), 30_000)
        assertEquals(emptySet<Any>(), shown(59_999))
        assertEquals(setOf(MEDIA), shown(60_000))
    }

    @Test fun `the broadcast takes both pages by default and gives them back on request`() {
        ClusterYield.receiver.onReceive(RuntimeEnvironment.getApplication(), Intent("something.else"))
        val now = android.os.SystemClock.elapsedRealtime()
        assertEquals(both, shown(now))
        send(page = null)
        assertEquals(emptySet<Any>(), shown(now))
        send(page = null, hidden = false)
        assertEquals(both, shown(now))
    }

    @Test fun `the broadcast names one page`() {
        val now = android.os.SystemClock.elapsedRealtime()
        send("media")
        assertEquals(setOf(NAVIGATION), shown(now))
        send("navigation")
        send("media", hidden = false)
        assertEquals(setOf(MEDIA), shown(now))
    }
}
