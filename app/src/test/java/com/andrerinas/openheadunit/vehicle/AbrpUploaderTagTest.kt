package com.andrerinas.openheadunit.vehicle

import android.net.TrafficStats
import com.andrerinas.openheadunit.utils.DataTag
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** MG4Dash counts the ABRP uploads by their socket tag; the thread's own tag comes back after. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class AbrpUploaderTagTest {
    private val network = AbrpUploader.openConnection

    @After fun restore() {
        AbrpUploader.openConnection = network
        TrafficStats.clearThreadStatsTag()
    }

    /** ABRP without network: notes the thread's socket tag when it connects, then accepts. */
    private class FakeConnection(url: URL, private val seen: MutableList<Int>) : HttpURLConnection(url) {
        override fun connect() {
            if (connected) return
            seen.add(TrafficStats.getThreadStatsTag())
            connected = true
        }
        override fun getOutputStream(): OutputStream { connect(); return ByteArrayOutputStream() }
        override fun getResponseCode(): Int { connect(); return 200 }
        override fun getInputStream(): InputStream { connect(); return ByteArrayInputStream("{\"status\":\"ok\"}".toByteArray()) }
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    @Test fun `an upload opens its socket with the tag MG4Dash counts`() {
        val seen = mutableListOf<Int>()
        AbrpUploader.openConnection = { FakeConnection(it, seen) }
        TrafficStats.setThreadStatsTag(7)
        val (outcome, _) = AbrpUploader.send("key", "token", "{\"utc\":1,\"soc\":50}")
        assertEquals(AbrpUploader.Outcome.ACCEPTED, outcome)
        assertEquals(listOf(DataTag.INTERNET), seen)
        assertEquals(7, TrafficStats.getThreadStatsTag())
    }
}
