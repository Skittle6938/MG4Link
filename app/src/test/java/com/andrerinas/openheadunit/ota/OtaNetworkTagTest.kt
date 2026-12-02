package com.andrerinas.openheadunit.ota

import android.net.TrafficStats
import com.andrerinas.openheadunit.utils.DataTag
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler

/** MG4Dash counts the update traffic by its socket tag: every hop opens with it, the thread's own tag back after. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class OtaNetworkTagTest {

    @After fun clear() = TrafficStats.clearThreadStatsTag()

    /** A connection without network: notes the thread's socket tag when it connects, then answers. */
    private class FakeConnection(url: URL, private val code: Int, private val location: String?,
                                 private val seen: MutableList<Int>) : HttpURLConnection(url) {
        override fun connect() {
            if (connected) return
            seen.add(TrafficStats.getThreadStatsTag())
            connected = true
        }
        override fun getResponseCode(): Int { connect(); return code }
        override fun getHeaderField(name: String?): String? = if (name == "Location") location else null
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    /** Answers each URL from [answers] (code and redirect), noting the tags in [seen]. */
    private fun handler(answers: Map<String, Pair<Int, String?>>, seen: MutableList<Int>) = object : URLStreamHandler() {
        override fun openConnection(u: URL): URLConnection {
            val (code, location) = answers.getValue(u.toString())
            return FakeConnection(u, code, location, seen)
        }
    }

    @Test fun `the update check opens its socket with the tag MG4Dash counts`() {
        val seen = mutableListOf<Int>()
        val start = URL(OtaUrls.RELEASES_API)
        val url = URL(start.protocol, start.host, -1, start.file, handler(mapOf(OtaUrls.RELEASES_API to (200 to null)), seen))
        TrafficStats.setThreadStatsTag(7)
        val connection = OtaNetwork.get(null, url, 1000, 1000, null)
        assertEquals(200, connection.responseCode)
        assertEquals(listOf(DataTag.INTERNET), seen)
        assertEquals(7, TrafficStats.getThreadStatsTag())
    }

    @Test fun `every redirect of a download is tagged too`() {
        val seen = mutableListOf<Int>()
        val asset = "https://github.com/${OtaUrls.REPO}/releases/download/v1/MG4Link.apk"
        val file = "https://objects.githubusercontent.com/release/MG4Link.apk"
        val answers = mapOf(asset to (302 to file), file to (200 to null))
        val start = URL(asset)
        val url = URL(start.protocol, start.host, -1, start.file, handler(answers, seen))
        TrafficStats.setThreadStatsTag(7)
        assertEquals(200, OtaNetwork.get(null, url, 1000, 1000, null).responseCode)
        assertEquals(listOf(DataTag.INTERNET, DataTag.INTERNET), seen)
        assertEquals(7, TrafficStats.getThreadStatsTag())
    }
}
