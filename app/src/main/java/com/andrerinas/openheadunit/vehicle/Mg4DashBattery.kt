package com.andrerinas.openheadunit.vehicle

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream

/**
 * What MG4 Dash knows about the battery, read from its own settings file.
 *
 * Both apps are platform-signed with the system shared user id, so DiAuto may read MG4 Dash's
 * preferences directly; on a phone build, or without MG4 Dash, [read] returns null.
 *
 * MG4 Dash measures the usable capacity while driving (`cap_samples`: last 30 days, otherwise all,
 * weighted by their charge drop), which stands in until DiAuto's own measurement has a sample, and
 * has a battery chosen in its settings (`battery_model`). When none was chosen, the one nearest to
 * the measurement is used instead of MG4 Dash's 51 kWh default.
 */
object Mg4DashBattery {
    const val PACKAGE = "app.mg4dash"
    private const val PREFS_FILE = "shared_prefs/mg4launcher.xml"
    private const val MONTH_MS = 30L * 24 * 3600_000L

    data class Reading(
        /** Nameplate kWh (51, 64 or 77), or null when MG4 Dash has neither a choice nor a measurement. */
        val pack: Int?,
        /** True when the battery was chosen in MG4 Dash's settings rather than inferred. */
        val packChosen: Boolean,
        /** Usable capacity measured by MG4 Dash today, kWh. */
        val measuredKwh: Float?,
        /** MG4 Dash's samples (date, kWh, drop, odometer km "m" when it has it), for the log. */
        val samples: List<BatteryCapacityMeter.Sample> = emptyList(),
    )

    @Volatile private var cached: Reading? = null
    @Volatile private var cachedStamp = Long.MIN_VALUE

    fun read(context: Context): Reading? {
        // While MG4 Dash is being updated its file is briefly out of reach: the last reading holds,
        // instead of Maps getting the default 95 % for a few seconds.
        val file = prefsFile(context) ?: return cached
        // While MG4 Dash rewrites its settings, the previous file waits as a .bak copy and the file
        // itself is empty or cut short (also after a power cut mid-write): the last reading holds.
        if (File(file.path + ".bak").exists()) return cached
        val stamp = file.lastModified()
        if (stamp == cachedStamp) return cached
        // A file that can't be read whole is read again next time, and never taken as a reset.
        val raw = runCatching { file.inputStream().use { parseRaw(it) } }.getOrNull() ?: return cached
        runCatching { sampleTimes(raw.second)?.let { BatteryCapacityMeter.followDashReset(context, it) } }
        // After a reset with no battery chosen MG4 Dash has nothing to give: null, not the old value.
        val reading = fromValues(raw.first, raw.second, System.currentTimeMillis())
        cached = reading
        cachedStamp = stamp
        return reading
    }

    /** Forgets the last reading, as a fresh start of MG4Link does (unit tests). */
    internal fun forgetLastReading() {
        cached = null
        cachedStamp = Long.MIN_VALUE
    }

    private fun prefsFile(context: Context): File? = runCatching {
        val dataDir = context.packageManager.getApplicationInfo(PACKAGE, 0).dataDir
        File(dataDir, PREFS_FILE).takeIf { it.canRead() }
    }.getOrNull()

    internal fun parse(xml: InputStream, now: Long): Reading? =
        parseRaw(xml)?.let { fromValues(it.first, it.second, now) }

    /**
     * MG4 Dash's `battery_model` and raw `cap_samples` JSON, or null unless the whole file was read
     * up to its closing `</map>`: an empty or cut file, as while MG4 Dash writes it, says nothing.
     */
    internal fun parseRaw(xml: InputStream): Pair<Int?, String?>? = runCatching {
        val parser = Xml.newPullParser()
        parser.setInput(xml, null)
        var model: Int? = null
        var samples: String? = null
        var complete = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.getAttributeValue(null, "name")) {
                    "battery_model" -> model = parser.getAttributeValue(null, "value")?.toIntOrNull()
                    "cap_samples" -> samples = parser.nextText()
                }
                XmlPullParser.END_TAG -> if (parser.depth == 1 && parser.name == "map") complete = true
            }
        }
        if (complete) model to samples else null
    }.getOrNull()

    internal fun fromValues(model: Int?, samplesJson: String?, now: Long): Reading? {
        val measured = measuredKwh(samplesJson, now)
        val chosen = model?.takeIf { pack -> BatteryCapacityResolver.PACKS.any { it.first == pack } }
        val pack = chosen ?: measured?.let(BatteryCapacityResolver::nearestPack) ?: return null
        return Reading(pack, chosen != null, measured, samples(samplesJson))
    }

    /**
     * The dates of all MG4 Dash's samples, whatever their values; empty when it has none (the key
     * absent or an empty list, as after its reset), null when the list can't be read, which is not
     * taken as a reset.
     */
    internal fun sampleTimes(samplesJson: String?): List<Long>? {
        if (samplesJson.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(samplesJson) }.getOrNull() ?: return null
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optLong("t", 0L)?.takeIf { it > 0L } }
    }

    internal fun samples(samplesJson: String?): List<BatteryCapacityMeter.Sample> {
        if (samplesJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(samplesJson)
            (0 until arr.length()).map { i ->
                arr.getJSONObject(i).let { o ->
                    BatteryCapacityMeter.Sample(o.getLong("t"), o.getDouble("k").toFloat(), o.getDouble("d").toFloat(),
                        if (o.has("m")) o.getDouble("m").toFloat() else null)
                }
            }
        }.getOrNull()?.filter { it.drop > 0f && it.kwh.isFinite() } ?: emptyList()
    }

    private fun measuredKwh(samplesJson: String?, now: Long): Float? {
        if (samplesJson.isNullOrBlank()) return null
        val all = runCatching {
            val arr = JSONArray(samplesJson)
            (0 until arr.length()).map { i ->
                arr.getJSONObject(i).let { o -> Triple(o.getLong("t"), o.getDouble("k"), o.getInt("d")) }
            }
        }.getOrNull()?.filter { it.third > 0 && it.second.isFinite() } ?: return null
        val recent = all.filter { now - it.first < MONTH_MS }.ifEmpty { all }
        // The median weighted by drop, as MG4 Dash shows it, not the average (#94).
        return BatteryCapacityMeter.weightedMedian(recent.map { it.second.toFloat() to it.third.toDouble() })
    }
}
