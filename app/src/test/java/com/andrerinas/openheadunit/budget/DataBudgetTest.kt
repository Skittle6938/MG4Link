package com.andrerinas.openheadunit.budget

import android.app.Application
import android.content.Context
import com.andrerinas.openheadunit.utils.LogFilesHelper
import com.andrerinas.openheadunit.vehicle.AbrpSample
import com.andrerinas.openheadunit.vehicle.AbrpSchedule
import com.andrerinas.openheadunit.vehicle.AbrpTelemetry
import com.andrerinas.openheadunit.vehicle.AbrpUploader
import com.andrerinas.openheadunit.vehicle.BatteryCapacityMeter
import com.andrerinas.openheadunit.vehicle.Mg4DashBattery
import com.andrerinas.openheadunit.vehicle.TripLog
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Budgets of what MG4Link writes to the head unit's storage (its eMMC wears with every write) and
 * sends over the car's 4G, in the situations that last: driving, recording a trip, waiting parked
 * with the car on, and ABRP uploads. A change that writes or sends far more than today fails here,
 * with the figure, before it reaches a car. The budgets are about twice what this version uses
 * (printed by each test).
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class DataBudgetTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private var clock = 50_000_000L

    @Before
    fun setUp() {
        Mg4DashBattery.forgetLastReading()
        BatteryCapacityMeter.clear(context)
        flushPrefs()
    }

    @After
    fun tearDown() {
        BatteryCapacityMeter.clear(context)
        Mg4DashBattery.forgetLastReading()
        AbrpUploader.openConnection = defaultConnection
    }

    private val defaultConnection = AbrpUploader.openConnection

    /** Settings saved with apply() are written by a background queue: waits for it, as time passes on the car. */
    private fun flushPrefs() {
        runCatching { Class.forName("android.app.QueuedWork").getMethod("waitToFinish").invoke(null) }
    }

    /**
     * Bytes written under the app's data folder, checked after each step: a file that grew by
     * appending counts its new bytes, a file rewritten counts its whole size (as the storage does).
     */
    private inner class WriteMeter(private val root: File = context.filesDir.parentFile!!) {
        private val seen = mutableMapOf<String, ByteArray>()
        var bytes = 0L
            private set
        var rewrites = 0
            private set

        init { snapshot(count = false) }

        fun step() {
            flushPrefs()
            snapshot(count = true)
        }

        private fun snapshot(count: Boolean) {
            root.walkTopDown().filter { it.isFile }.forEach { file ->
                val content = file.readBytes()
                val before = seen[file.path]
                if (count && (before == null || !before.contentEquals(content))) {
                    val appended = before != null && content.size > before.size &&
                        content.copyOfRange(0, before.size).contentEquals(before)
                    bytes += if (appended) (content.size - before!!.size).toLong() else content.size.toLong()
                    rewrites++
                }
                seen[file.path] = content
            }
        }
    }

    private fun report(name: String, value: Long, budget: Long, unit: String = "bytes") {
        println("DataBudget: $name = $value $unit (budget $budget)")
        assertTrue("$name: $value $unit, over the budget of $budget", value <= budget)
    }

    @Test
    fun `an hour of driving writes little`() {
        val meter = WriteMeter()
        var soc = 80.0
        repeat(3600) { second ->
            clock += 1_000L
            soc -= 15_000.0 / 1000.0 / 3600.0 / 61.0 * 100.0
            BatteryCapacityMeter.reading(context, 15_000f, soc.toInt(), soc.toFloat(), plugged = false, nowMs = clock)
            if (second % 60 == 0) Mg4DashBattery.read(context)
            meter.step()
        }
        report("driving, 1 h written", meter.bytes, 60_000)
        report("driving, 1 h file writes", meter.rewrites.toLong(), 240, "writes")
    }

    @Test
    fun `an hour parked with the car on writes little`() {
        val meter = WriteMeter()
        var soc = 60.0
        repeat(3600) {
            clock += 1_000L
            soc -= 1_500.0 / 1000.0 / 3600.0 / 61.0 * 100.0
            BatteryCapacityMeter.reading(context, 1_500f, soc.toInt(), soc.toFloat(), plugged = false, nowMs = clock)
            meter.step()
        }
        report("parked, 1 h written", meter.bytes, 40_000)
        report("parked, 1 h file writes", meter.rewrites.toLong(), 240, "writes")
    }

    /**
     * A recorded trip (Settings, opt-in) rewrites its file every minute while it grows: an hour of
     * driving with the climate and the outside temperature changing every 10 minutes.
     */
    @Test
    fun `an hour of trip recording writes little`() {
        val trip = TripLog(JSONObject().put("version", "Standard 51 kWh").put("diauto", "test"), null, 80f)
        // Maps' forecast, one a minute with protocol 5.1 and above.
        val stop = com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.AtDistance(150_000, 20_000, 5_400)
        val forecast = com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.Forecast(stop,
            com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.AtDistance(200_000, 0, 7_200), null,
            listOf(com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.Stop(stop, null)), 0)
        var written = 0L
        var soc = 80f
        for (second in 1..3600) {
            soc -= 0.006f
            val period = second / 600
            trip.tick(1f, 90f, 15_000f, soc, 8f + period, period % 2 == 0, null, 380f, 40f,
                TripLog.Extras(altitudeM = 100.0 + second % 50, packTempC = 25f, cabinTempC = 21f, setTempC = 21f,
                    fanStep = 3, acOn = true, regenLevel = 2, driveMode = 3))
            if (second % 60 == 0) trip.addMapsForecast(soc, 30_000, forecast)
            // TripRecorder.save: the whole trip, every SAVE_MS (60 s).
            if (second % 60 == 0) written += trip.toJson().toString().toByteArray().size
        }
        report("trip recording, 1 h written", written, 600_000)
    }

    /** The log folder (on by default) never takes more than its cap, however much is logged. */
    @Test
    fun `the logs stay under their cap on the storage`() {
        val dir = File(context.cacheDir, "budget-logs").apply { deleteRecursively(); mkdirs() }
        val chunk = ByteArray(1024 * 1024) { 'x'.code.toByte() }
        repeat(60) { i ->
            LogFilesHelper.rotateLogs(dir)
            File(dir, "${LogFilesHelper.LOG_FILE_PREFIX}$i.txt").apply { writeBytes(chunk); setLastModified(1_000_000L + i * 1000L) }
        }
        LogFilesHelper.rotateLogs(dir)
        val total = dir.listFiles()!!.sumOf { it.length() }
        report("log folder on the storage", total, LogFilesHelper.DEFAULT_MAX_TOTAL_SIZE)
        dir.deleteRecursively()
    }

    /** An hour of driving with ABRP on: one upload every 10 s at most, counted as sent. */
    @Test
    fun `ABRP sends little over the 4G`() {
        var sent = 0L
        AbrpUploader.openConnection = { url -> CountingConnection(url) { sent += it } }
        val sample = AbrpSample(utc = 1_700_000_000L, soc = 61.04, powerKw = 12.346, speedKmh = 87.0,
            lat = 45.1234567, lon = 4.7654321, elevation = 210.0, heading = 182.0, isCharging = false,
            isParked = false, extTempC = 8.5, battTempC = 24.0, estBatteryRangeKm = 250.0,
            odometerKm = 12_345.6, soh = 97.5, capacityKwh = 61.7)
        var last = -1L
        var uploads = 0
        for (ms in 0L until 3_600_000L step 5_000L) { // AbrpUploader ticks every 5 s
            if (last >= 0 && ms - last < AbrpSchedule.intervalMs(sample, failures = 0)) continue
            last = ms
            uploads++
            AbrpUploader.send("an-api-key-of-usual-length-0123456789", "a-user-token-of-usual-length-0123456789",
                AbrpTelemetry.json(sample))
        }
        report("ABRP uploads per hour", uploads.toLong(), 400, "uploads")
        report("ABRP, 1 h sent and received", sent, 750_000)
    }

    /**
     * Counts what an HTTP exchange puts on the network, without one: the request line and
     * headers (URL, key, the usual headers), the body, and the reply.
     */
    private class CountingConnection(url: URL, private val count: (Long) -> Unit) : HttpURLConnection(url) {
        private val reply = "{\"status\":\"ok\"}".toByteArray()
        private val body = ByteArrayOutputStream()
        private var headers = 0L
        override fun connect() {
            if (connected) return
            headers = requestProperties.entries.sumOf { (k, v) -> k.length + v.sumOf { it.length } + 4L }
            connected = true
        }
        override fun getOutputStream(): OutputStream { connect(); return body }
        override fun getResponseCode(): Int {
            connect()
            // Request line, Host, User-Agent, Content-Length, Connection; reply status and headers.
            count(url.toString().length + headers + body.size() + 250L + 250L + reply.size)
            return 200
        }
        override fun getInputStream(): InputStream { connect(); return ByteArrayInputStream(reply) }
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }
}
