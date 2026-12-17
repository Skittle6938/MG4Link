package com.andrerinas.openheadunit.vehicle

import android.content.Context
import android.os.storage.StorageManager
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.saic.SaicClimate
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records every drive by itself while the option is on, with the battery forecasts Google Maps sends
 * along the way (protocol above 5.0), and keeps in a file of its own, for a USB stick, each one that
 * can check them ([TripLog.rejection]). A drive starts when the car moves and ends once parked,
 * charging or switched off; it is saved along the way, once Maps has forecast something, so a car
 * switched off loses nothing.
 *
 * Also records while either consumption learning is on ([ConsumptionLearning], [OwnLearning]),
 * which read each trip at its end; the trip is then only kept as a file when trips are recorded.
 */
object TripRecorder {
    private const val TAG = "MG4Link"
    private const val DIR = "trips"
    private const val ACTIVE = "active.json"
    /**
     * Saved along the way for a cut of the power or a restart of the app; the car's stop saves the
     * rest ([onShutdown]). Every minute: the learning's fields made each Maps forecast twice as long.
     */
    private const val SAVE_MS = 60_000L
    /** With only the consumption learning recording: fewer writes, the car's stop saves the rest. */
    private const val LEARNING_SAVE_MS = 120_000L
    /** A forecast this soon after the model sent changed may still come from the one before. */
    private const val SETTLE_MS = 60_000L
    /** 1 Jan 2026: before it, the head unit's clock is not set yet. */
    private const val CLOCK_SET_MS = 1_767_225_600_000L
    private const val PARKED_S = 300f
    private const val OFF_GAP_MS = 300_000L
    private const val MAX_STEP_S = 5f
    private const val CLIMATE_MS = 5_000L
    private const val USB_FOLDER = "MG4Link-trips"
    private const val ODOMETER_START = "odometerStartKm"

    @Volatile private var log: TripLog? = null
    private var loaded = false
    private var lastTickMs = 0L
    private var lastSaveMs = 0L
    private var climateReadMs = 0L
    private var climateOn: Boolean? = null
    private var tempC: Float? = null
    private var slow: TripLog.Extras? = null
    /** When the last Maps forecast put in the trip was sent. */
    private var forecastAtMs = 0L
    /** When MG4Link's own forecast was last put in the trip, while another app guided. */
    private var ownAtMs = 0L
    /** Maps' forecasts come once a minute: MG4Link's own as often while another app guides (#114). */
    private const val OWN_EVERY_MS = 60_000L

    /**
     * In a trip's header: MG4Dash's True SOC table ([TrueSoc]) its battery figures are in, the one
     * at its start, kept to its end so that the energy used is measured with one table; absent for
     * the car's own %.
     */
    internal const val TRUE_SOC = "trueSoc"
    /** In a trip's header: the True SOC changed much on the way ([scaleChanged]), the trip teaches nothing. */
    internal const val TRUE_SOC_CHANGED = "trueSocChanged"
    /** The trip [tripScale] was read for, from its header. */
    private var scaleTrip: TripLog? = null
    private var tripScale: TrueSoc.Table? = null
    /** The table last compared with the trip's ([checkScale]), and for which trip. */
    private var scaleSeenTrip: TripLog? = null
    private var scaleSeen: TrueSoc.Table? = null

    private fun dir(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }

    /** Picks up a trip left active by a restart of the app or the car. */
    @Synchronized
    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val file = File(dir(context), ACTIVE)
        if (!file.exists()) return
        val saved = runCatching { TripLog.fromJson(JSONObject(file.readText())) }.getOrNull()
        if (saved == null) {
            file.delete()
            return
        }
        log = saved
        // A clock not set yet (the head unit boots at 2019) only follows a stop of the car.
        val now = System.currentTimeMillis()
        if (now < CLOCK_SET_MS || now - file.lastModified() > OFF_GAP_MS) finish(context, "car_off")
    }

    /** The slow readings, with the GPS altitude of this second (no position is kept). */
    @android.annotation.SuppressLint("MissingPermission")
    private fun extras(context: Context): TripLog.Extras? {
        // The fixes MG4Link already receives for Android Auto; the last known location of the
        // provider was too old on the car to be used (climb stayed 0, #19).
        val fresh = android.os.SystemClock.elapsedRealtime() - com.andrerinas.openheadunit.location.GpsAltitude.lastAltitudeAtMs < 10_000
        val altitude = if (fresh) com.andrerinas.openheadunit.location.GpsAltitude.lastAltitudeM else runCatching {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?.takeIf { it.hasAltitude() && System.currentTimeMillis() - it.time < 10_000 }?.altitude
        }.getOrNull()
        val s = slow ?: return altitude?.let { TripLog.Extras(altitudeM = it) }
        return TripLog.Extras(altitude, s.packTempC, s.cabinTempC, s.setTempC, s.fanStep, s.acOn, s.regenLevel, s.driveMode)
    }

    /** False when the car's charge can't be read, or it is plugged in. */
    private fun start(context: Context, reading: EVHardware.CapacityReading): Boolean {
        if (reading.plugged) return false
        val car = reading.precisePercent ?: reading.percent?.toFloat() ?: return false
        // MG4Dash's True SOC as it is now: the trip's battery figures stay in its scale to the end.
        val table = TrueSoc.table
        val percent = shown(table, car)
        val settings = App.provide(context).settings
        val battery = BatteryCapacityResolver.current(context)
        // The net figure, not net x SoH: a cold 64 kWh pack read as a 51 kWh one (#22).
        val variant = Mg4Variant.resolve(settings.mg4Variant, (battery.netKwh * 1000).toInt())
        val header = JSONObject().apply {
            put("started", SimpleDateFormat("yyyy-MM-dd'T'HH", Locale.US).format(Date()))
            put("diauto", BuildConfig.VERSION_NAME)
            put("firmware", FirmwareInfo.getDetectedString())
            EVHardware.getOdometerKm()?.let { put(ODOMETER_START, it.toDouble()) }
            put("version", variant.label)
            put("netKwh", battery.netKwh.toDouble())
            put("sohPercent", battery.sohPercent.toDouble())
            put("sohSource", battery.sohSource.name)
            // Where the capacity comes from (MANUAL: set by hand; CAR: read from the car or its type;
            // DEFAULT: a guess) and the energy measured from charging, whatever the settings say.
            put("netSource", battery.netSource.name)
            battery.measuredKwh?.let { put("measuredKwh", it.toDouble()) }
            battery.pack?.let { put("packKwh", it) }
            // Charge to the tenth from the BMS, or whole percent.
            put("precisePercent", reading.precisePercent != null)
            table?.let { put(TRUE_SOC, it.raw) }
            put("modelRolling", Mg4MapsEnergyModel.ROLLING.toDouble())
            // Tyre pressures (kPa) at the start, front left, front right, rear left, rear right: rolling resistance.
            put("tireKpa", org.json.JSONArray().also { a ->
                EVHardware.Wheel.values().forEach { w ->
                    val kpa = runCatching { EVHardware.getTirePressureKpa(w) }.getOrNull()
                    if (kpa != null) a.put(kpa.toDouble()) else a.put(JSONObject.NULL)
                }
            })
            put("capacitySentKwh", battery.effectiveKwh.toDouble())
            // Maps always gets the consumption model since 2.2.8; older trips may say it did not.
            put("mapsModel", true)
            // Maps' own forecast at the start, when the phone sends one (protocol above 5.0).
            MapsEnergyForecast.current()?.let { f ->
                put("mapsForecastStart", JSONObject().apply {
                    put("destinationWh", f.destinationWh ?: JSONObject.NULL)
                    put("km", f.totalMeters / 1000.0)
                    put("charges", f.chargingStops)
                })
            }
        }
        // What the consumption learning sends during the trip, when it is on.
        runCatching { ConsumptionLearning.tripHeader(context, variant) }.getOrNull()?.let { header.put(ConsumptionLearning.HEADER, it) }
        // And the other apps' learning's, for a trip another app guides (#114).
        runCatching { OwnLearning.tripHeader(context, variant) }.getOrNull()?.let { header.put(OwnLearning.HEADER, it) }
        ConsumptionLearning.drainPace()
        lastTickMs = 0L
        lastSaveMs = 0L
        climateReadMs = 0L
        val trip = TripLog(header, null, percent)
        log = trip
        scaleTrip = trip
        tripScale = table
        scaleSeenTrip = trip
        scaleSeen = table
        // Nothing written yet: a drive Maps forecasts nothing for can't be kept.
        AppLog.i("$TAG trip recording started at $percent %" + if (table != null) " (True SOC, car $car %)" else "")
        return true
    }

    private fun shown(table: TrueSoc.Table?, carPercent: Float): Float =
        table?.shown(carPercent.toDouble())?.toFloat() ?: carPercent

    /** The True SOC table [trip]'s battery figures are in, from its header (also for a trip picked up after a restart). */
    private fun scaleOf(trip: TripLog): TrueSoc.Table? {
        if (scaleTrip !== trip) {
            scaleTrip = trip
            tripScale = TrueSoc.parse(trip.header.optString(TRUE_SOC, "").ifEmpty { null }).table
        }
        return tripScale
    }

    /** Compares the True SOC with [trip]'s own ([scaleChanged]) when it changed since the last look. */
    private fun checkScale(context: Context, trip: TripLog) {
        val now = TrueSoc.table
        if (scaleSeenTrip === trip && scaleSeen === now) return
        scaleSeenTrip = trip
        scaleSeen = now
        scaleChanged(context, trip, scaleOf(trip), now)
    }

    /**
     * MG4Dash's True SOC turned on or off since [trip] started ([from], its own table, to [to]), or a
     * point moved by more than [TrueSoc.MOVE_LIMIT]: Maps got its energy in another scale on the
     * way, so neither learning reads the trip, as after a change of their settings. Once per trip;
     * true when it just happened.
     */
    internal fun scaleChanged(context: Context, trip: TripLog, from: TrueSoc.Table?, to: TrueSoc.Table?): Boolean {
        if (trip.header.optBoolean(TRUE_SOC_CHANGED) || !TrueSoc.changedMuch(from, to)) return false
        trip.header.put(TRUE_SOC_CHANGED, true)
        if (trip.header.has(ConsumptionLearning.HEADER)) ConsumptionLearning.onSettingsChanged(context)
        if (trip.header.has(OwnLearning.HEADER)) OwnLearning.onSettingsChanged(context)
        AppLog.i("$TAG True SOC changed during the trip (${TrueSoc.describe()}): it teaches nothing")
        return true
    }

    /** One reading, every second, while trips are recorded: a trip starts when the car moves. */
    @Synchronized
    fun tick(context: Context, reading: EVHardware.CapacityReading, nowMs: Long) {
        load(context)
        if (log == null) {
            val moving = (EVHardware.getVehicleSpeedKmh() ?: 0f) >= TripLog.MOVING_KMH
            if (!moving || !start(context, reading)) return
        }
        val trip = log ?: return
        // The car slept with the app still alive: as good as switched off.
        if (lastTickMs != 0L && nowMs - lastTickMs > OFF_GAP_MS) {
            finish(context, "car_off")
            return
        }
        val dt = if (lastTickMs == 0L) 0f else ((nowMs - lastTickMs) / 1000f).coerceIn(0f, MAX_STEP_S)
        lastTickMs = nowMs
        if (lastTickMs - climateReadMs >= CLIMATE_MS) {
            climateReadMs = lastTickMs
            climateOn = runCatching { SaicClimate.powerOn() }.getOrNull()
            tempC = runCatching { SaicClimate.outsideTempCelsius() ?: EVHardware.getOutsideTempCelsius() }.getOrNull()
                ?.takeIf { it in -40f..60f }
                ?.let { Math.round(it).toFloat() }
            slow = TripLog.Extras(
                packTempC = runCatching { EVHardware.getBatteryTemperatureCelsius() }.getOrNull()?.takeIf { it in -40f..80f },
                cabinTempC = runCatching { EVHardware.getCabinTemperatureCelsius() }.getOrNull()?.takeIf { it in -40f..80f },
                setTempC = runCatching { EVHardware.getTemperatureSetCelsius() }.getOrNull()?.takeIf { it in 10f..35f },
                fanStep = runCatching { EVHardware.getFanSpeed() }.getOrNull()?.takeIf { it in 0..20 },
                // The car's own climate service first: the generic property answers on no MG4 seen so far (#14).
                acOn = runCatching { SaicClimate.acOn() }.getOrNull() ?: runCatching { EVHardware.getAcOn() }.getOrNull(),
                regenLevel = runCatching { EVHardware.getRegenLevel()?.value }.getOrNull(),
                driveMode = runCatching { EVHardware.getDriveMode()?.value }.getOrNull(),
            )
        }
        val speed = EVHardware.getVehicleSpeedKmh()?.coerceAtLeast(0f) ?: 0f
        trip.plugged = trip.plugged || reading.plugged
        // Test values change what Maps gets: the consumption learning leaves the trip aside.
        if (Mg4MapsEnergyModel.test.active) trip.header.put(ConsumptionLearning.TEST_VALUES, true)
        // The battery in the scale the trip started with (MG4Dash's True SOC or the car's %).
        checkScale(context, trip)
        val percentNow = (reading.precisePercent ?: reading.percent?.toFloat())?.let { shown(scaleOf(trip), it) }
        // The heating and A/C of the model's climate table, for the consumption learning's shares.
        val (heatW, coolW) = variant(trip)?.let { Mg4MapsEnergyModel.climateExtraW(it, tempC, climateOn, slow?.acOn) } ?: (0f to 0f)
        trip.tick(dt, speed, reading.powerW, percentNow, tempC, climateOn, model(trip),
            reading.volts, reading.amps, extras(context), heatW, coolW)
        ConsumptionLearning.drainPace().let { (pace2S, paceS) -> trip.addPace(pace2S, paceS) }
        fun sentFor(atMs: Long): TripLog.Sent? = Mg4EnergyReporter.lastSent?.let {
            val model = it.takeIf { _ -> atMs - it.modelSinceMs >= SETTLE_MS }?.model
            TripLog.Sent(it.reserveWh, model?.a, model?.c, model?.aux?.sumOf { row -> row.second }, model?.tempC, model?.let { _ -> it.live })
        }
        // Each forecast Maps sends (once a minute, from protocol 5.1 on), against the battery now.
        val maps = MapsEnergyForecast.current(nowMs)
        maps?.takeIf { it.atMs != forecastAtMs }?.let { f ->
            forecastAtMs = f.atMs
            trip.addMapsForecast(percentNow, Mg4EnergyReporter.lastSent?.sentWh, f, sentFor(f.atMs))
        }
        // No Maps forecast while another app guides (Waze...): MG4Link's own, for the learning (#114).
        if (maps == null && nowMs - ownAtMs >= OWN_EVERY_MS) ownForecast(trip, percentNow, nowMs)
        when {
            reading.plugged -> finish(context, "charging")
            // A short move then a long wait too: the next drive starts a trip of its own.
            trip.stoppedFor >= PARKED_S -> finish(context, "parked")
            // Only a trip Maps forecast something for may be kept: no need to write the others.
            trip.mapsForecasts.isNotEmpty() && nowMs - lastSaveMs >= saveEvery(context) -> {
                lastSaveMs = nowMs
                save(context)
            }
        }
    }

    private fun ownForecast(trip: TripLog, percent: Float?, nowMs: Long) {
        val arrival = com.andrerinas.openheadunit.hud.ArrivalBattery
        val meters = arrival.remaining(nowMs) ?: return
        val seconds = arrival.remainingSeconds(nowMs)?.takeIf { it > 0 } ?: return
        val snap = Mg4EnergyProvider.snapshot() ?: return
        val own = arrival.own(nowMs, snap.currentWh) ?: return
        ownAtMs = nowMs
        val m = own.inputs.model
        // The model and reserve the estimate was made with, as a Maps forecast records what Maps was sent.
        val sent = TripLog.Sent(own.inputs.reserveWh, m.a, m.c, m.aux.sumOf { it.second }, m.tempC, own.inputs.live)
        trip.addOwnForecast(percent, StartReserve.sentWh(snap.currentWh, own.inputs.reserveWh), meters, seconds, own.wh, sent, own.rawWh)
    }

    private fun saveEvery(context: Context): Long =
        if (App.provide(context).settings.tripRecording) SAVE_MS else LEARNING_SAVE_MS

    private fun variant(trip: TripLog): Mg4Variant? =
        Mg4Variant.entries.firstOrNull { it.label == trip.header.optString("version") }

    /** The car goes off: the trip under way is written now, so that nothing is lost. */
    @Synchronized
    fun onShutdown(context: Context) {
        val trip = log ?: return
        if (trip.mapsForecasts.isNotEmpty()) runCatching { save(context) }
    }

    private fun model(trip: TripLog): TripLog.Model? {
        if (!trip.header.optBoolean("mapsModel")) return null
        val variant = variant(trip) ?: return null
        val model = Mg4MapsEnergyModel.build(variant, tempC, climateOn, acOn = slow?.acOn)
        return TripLog.Model(model.a, model.c, MapsModelTrip.auxWatts(model)) { MapsModelTrip.modelWatts(model, it) }
    }

    /**
     * Ends the trip, after the consumption learning read it; false when it is not kept as a file:
     * too short to say anything, or trips are not recorded ([keep], by default the option).
     */
    @Synchronized
    fun finish(context: Context, reason: String, keep: Boolean? = null): Boolean {
        val trip = log ?: return false
        log = null
        val active = File(dir(context), ACTIVE)
        // New corrections go to Maps now: the next trip's first forecasts are made with them, as its header says.
        if (ConsumptionLearning.onTripEnd(context, trip)) runCatching { Mg4EnergyReporter.resend() }
        OwnLearning.onTripEnd(context, trip)
        val rejection = trip.rejection()
        if (rejection != null || !(keep ?: App.provide(context).settings.tripRecording)) {
            active.delete()
            AppLog.i("$TAG trip recording dropped ($reason, ${rejection ?: "trips not kept"}): %.1f km, %.1f to %.1f %%, %d Maps forecasts".format(
                Locale.US, trip.totalKm, trip.startPercent, trip.arrivalPercent, trip.mapsForecasts.size))
            return false
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH", Locale.US).format(Date())
        var target = File(dir(context), "trip_$stamp.json")
        var n = 2
        while (target.exists()) target = File(dir(context), "trip_${stamp}_${n++}.json")
        // The distance by the car's own odometer checks the one integrated from the speed; the
        // mileage itself doesn't leave the car.
        val json = trip.toJson(reason)
        val start = json.remove(ODOMETER_START) as? Number
        val end = runCatching { EVHardware.getOdometerKm() }.getOrNull()
        if (start != null && end != null) json.put("odometerKm", end - start.toDouble())
        target.writeText(json.toString(2))
        active.delete()
        AppLog.i("$TAG trip saved ($reason): %.1f km, %.1f to %.1f %%, Maps forecast %s %% from km %.1f".format(
            Locale.US, trip.totalKm, trip.startPercent, trip.arrivalPercent, trip.mapsArrivalPercent ?: "-",
            trip.mapsArrival()?.atKm ?: 0f))
        return true
    }

    private fun save(context: Context) {
        val trip = log ?: return
        val temp = File(dir(context), "$ACTIVE.tmp")
        temp.writeText(trip.toJson().toString())
        temp.renameTo(File(dir(context), ACTIVE))
    }

    private fun savedTrips(context: Context): List<File> =
        dir(context).listFiles { f -> f.name.startsWith("trip_") && f.name.endsWith(".json") }?.toList().orEmpty()

    fun savedCount(context: Context): Int = savedTrips(context).size

    class UsbMove(val count: Int, val folder: String)

    /** Trips copied to a USB stick, checked, then removed from the car; null with no stick or on failure. */
    fun moveToUsb(context: Context): UsbMove? {
        val target = usbFolder(context) ?: return null
        val moved = moveAll(savedTrips(context), target) ?: return null
        AppLog.i("$TAG $moved trips moved to ${target.path}")
        return UsbMove(moved, target.path)
    }

    /**
     * Copies each trip into [target] and deletes it from the car once [copy] says the copy holds
     * it; stops at the first that fails, with null. The number moved otherwise.
     */
    internal fun moveAll(trips: List<File>, target: File, copy: (File, File) -> Boolean = ::copySynced): Int? {
        var moved = 0
        for (file in trips) {
            // Reading the stick can throw too, a stick pulled out among them: the trip stays on the car.
            val dest = runCatching { stickFile(target, file) }
                .onFailure { AppLog.w("$TAG trip copy failed: ${it.message}") }
                .getOrNull() ?: return null
            if (!copy(file, dest)) return null
            file.delete()
            moved++
        }
        return moved
    }

    /**
     * Where [trip] goes on the stick: its own name, or the next free one when a different trip of
     * the same hour, moved earlier, already has it there (the names come from the car's folder only).
     */
    internal fun stickFile(target: File, trip: File): File {
        var dest = File(target, trip.name)
        var n = 2
        while (dest.isFile && !(dest.length() == trip.length() && dest.readBytes().contentEquals(trip.readBytes()))) {
            dest = File(target, "${trip.nameWithoutExtension}_${n++}.${trip.extension}")
        }
        return dest
    }

    /**
     * True once [to] holds [from]'s bytes on the stick itself: synced, not only in the car's write
     * cache, then read back. A stick pulled out or a car switched off before the flush left corrupt
     * copies and no trip on the car.
     */
    internal fun copySynced(from: File, to: File): Boolean = runCatching {
        val bytes = from.readBytes()
        java.io.FileOutputStream(to).use { out -> out.write(bytes); out.fd.sync() }
        to.readBytes().contentEquals(bytes)
    }
        .onFailure { AppLog.w("$TAG trip copy failed: ${it.message}") }
        .getOrDefault(false)

    /**
     * Where the car lets MG4Link write on the stick: its root as the system apps see it, or else the
     * folder Android gives every app there, which is always writable.
     */
    private fun usbFolder(context: Context): File? {
        val volume = runCatching {
            context.getSystemService(StorageManager::class.java).storageVolumes
                .firstOrNull { it.isRemovable && it.state == android.os.Environment.MEDIA_MOUNTED }
        }.getOrNull()
        if (volume == null) {
            AppLog.w("$TAG no USB stick mounted")
            return null
        }
        val path = runCatching { volume.javaClass.getMethod("getPath").invoke(volume) as? String }.getOrNull()
        val candidates = listOfNotNull(
            volume.uuid?.let { File("/mnt/media_rw/$it") },
            path?.let(::File),
            context.getExternalFilesDirs(null).filterNotNull().firstOrNull { d -> path != null && d.path.startsWith(path) },
        )
        for (root in candidates) {
            val folder = File(root, USB_FOLDER)
            val usable = runCatching {
                (folder.isDirectory || folder.mkdirs()) &&
                    File(folder, ".write").let { probe -> probe.writeText("ok"); probe.delete() }
            }.getOrDefault(false)
            if (usable) return folder
            AppLog.w("$TAG can't write trips to $folder")
        }
        return null
    }
}
