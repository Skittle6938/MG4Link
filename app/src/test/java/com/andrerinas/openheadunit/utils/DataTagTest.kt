package com.andrerinas.openheadunit.utils

import android.net.TrafficStats
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** MG4Dash counts MG4Link's internet data by this socket tag; the thread's own tag comes back after. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class DataTagTest {

    @After fun clear() = TrafficStats.clearThreadStatsTag()

    @Test fun `the tag agreed with MG4Dash is on while tagged, the previous one back after`() {
        assertEquals(0x4D470009, DataTag.INTERNET)
        TrafficStats.setThreadStatsTag(7)
        assertEquals(DataTag.INTERNET, DataTag.tagged { TrafficStats.getThreadStatsTag() })
        assertEquals(7, TrafficStats.getThreadStatsTag())
    }

    @Test fun `the previous tag comes back after a failure`() {
        TrafficStats.setThreadStatsTag(7)
        try {
            DataTag.tagged { throw java.io.IOException("no internet") }
            fail("the failure went through")
        } catch (_: java.io.IOException) {
        }
        assertEquals(7, TrafficStats.getThreadStatsTag())
    }
}
