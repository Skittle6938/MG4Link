package com.andrerinas.openheadunit.vehicle

import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapTransport
import com.andrerinas.openheadunit.aap.VehicleSensors
import com.andrerinas.openheadunit.aap.protocol.messages.RawVehicleEnergyModelEvent
import com.andrerinas.openheadunit.aap.protocol.messages.SensorEvent
import com.andrerinas.openheadunit.aap.protocol.messages.VehicleEnergyModelEvent
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Sends VehicleEnergyModel on sensor 23 and/or 25 while the phone has requested them.
 * Some AA/Maps builds start 25 instead of 23 — both must be served.
 *
 * Also sends the battery level and the car's range on the standard fuel sensor (6) once the phone
 * has asked for it: the real figures, without the start reserve taken off for Maps.
 */
object Mg4EnergyReporter {
    private const val TAG = "MG4Link"
    private const val INTERVAL_MS = 30_000L

    /** Outside temperature last put in DiAuto's model (see [Mg4MapsEnergyModel.heldTemp]). */
    @Volatile private var heldTemp: Float? = null
    @Volatile private var lastModel: Mg4MapsEnergyModel.Model? = null
    @Volatile private var lastModelAt = 0L
    /**
     * The models for MG4Link's own battery at arrival, never Maps' learned one (#114): the base one
     * and the one with the other apps' learning ([ownLearned], live pace correction aside).
     */
    @Volatile private var baseModel: Mg4MapsEnergyModel.Model? = null
    @Volatile private var ownModel: Mg4MapsEnergyModel.Model? = null
    @Volatile private var ownLearned: Mg4MapsEnergyModel.Learned? = null
    @Volatile private var ownModelAt = 0L

    /** How often MG4Link's own battery-at-arrival figure gets a new model and start reserve (#92). */
    private const val ARRIVAL_REFRESH_MS = 5_000L
    private var arrivalRefreshedAt = 0L
    private var arrivalLogged: Int? = null
    private var forecastLogged: String? = null

    private const val FUEL_SENSOR = 6

    /** The standard fuel sensor: asked for by the phone, and what it was last sent (executor thread). */
    @Volatile private var levelRequested = false
    private const val ODOMETER_SENSOR = 5
    @Volatile private var odometerRequested = false
    private var odometerSent: Int? = null
    private var odometerSentAt = 0L
    private var levelSent: VehicleSensors.Energy? = null
    private var levelSentAt = 0L

    private val requestedTypes = ConcurrentHashMap.newKeySet<Int>()
    private val vemEverSent = AtomicBoolean(false)
    private val transportRef = AtomicReference<AapTransport?>(null)
    private var tickFuture: ScheduledFuture<*>? = null
    private var lastSentElapsed = 0L

    /**
     * What Maps was last sent, for the trips recorded and the consumption learning: the energy
     * (start reserve taken off), that reserve, the model, its live air correction (1 = none) and
     * since when the same model has been sent (elapsed realtime).
     */
    class Sent(val sentWh: Int, val reserveWh: Int, val model: Mg4MapsEnergyModel.Model, val live: Float, val modelSinceMs: Long)

    @Volatile var lastSent: Sent? = null
        private set

    /** The energy last sent to Maps (start reserve taken off). */
    val lastSentWh: Int? get() = lastSent?.sentWh
    private var lastSkipLogMs = 0L
    private const val SKIP_LOG_EVERY_MS = 30_000L
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "diauto-mg4-vem").apply { isDaemon = true }
    }

    @Synchronized
    fun bind(transport: AapTransport) {
        // A new session's phone asks for the battery level sensor again: until it does, nothing is
        // sent, even when the session before was never unbound (see unbind).
        if (transportRef.get() !== transport) {
            levelRequested = false
            odometerRequested = false
            executor.execute { levelSent = null; levelSentAt = 0L; odometerSent = null; odometerSentAt = 0L }
        }
        transportRef.set(transport)
        MapsModelTrip.reset()
        // App.onCreate starts the provider only if the profile was already unlocked; a process born
        // during the locked boot never does, and no reading ever reached the phone. A connection
        // means the profile is unlocked, and start() is harmless when it is already running.
        App.instance?.let { app ->
            if (App.provide(app).settings.batteryForGoogleMaps) Mg4EnergyProvider.start(app)
        }
        if (tickFuture == null) {
            // A throw cancels a fixed-delay task for good, and tickFuture would still look scheduled:
            // Maps would get no battery for the rest of the session.
            tickFuture = executor.scheduleWithFixedDelay(
                { guarded("tick") { tick() } }, 1_000L, 1_000L, TimeUnit.MILLISECONDS
            )
        }
    }

    @Synchronized
    fun unbind(transport: AapTransport?) {
        // The cleanup of a session that ended can run after the next one has bound (it runs on
        // its own coroutine, and a second re-entrant pass sees no transport at all). Clearing then
        // dropped the sensors the new session's phone had just asked for, and Maps never got the
        // battery for the whole trip. Only the transport that is bound may unbind.
        if (transport == null || transportRef.get() !== transport) return
        transportRef.set(null)
        requestedTypes.clear()
        vemEverSent.set(false)
        levelRequested = false
        odometerRequested = false
        executor.execute { levelSent = null; levelSentAt = 0L; odometerSent = null; odometerSentAt = 0L }
        tickFuture?.cancel(false)
        tickFuture = null
    }

    fun onSensorStart(type: Int) {
        if (type == 23 || type == 25) {
            requestedTypes.add(type)
            AppLog.i("$TAG phone requested VEM sensor type=$type (active=$requestedTypes)")
            guarded("sensor start") { sendNow(force = true) }
        }
        if (type == FUEL_SENSOR) {
            levelRequested = true
            AppLog.i("$TAG phone requested the battery level sensor (type=$FUEL_SENSOR)")
            executor.execute { guarded("battery level") { sendLevel(force = true) } }
        }
        if (type == ODOMETER_SENSOR) {
            odometerRequested = true
            AppLog.i("$TAG phone requested the odometer sensor (type=$ODOMETER_SENSOR)")
            executor.execute { guarded("odometer") { sendOdometer(force = true) } }
        }
    }

    /** The odometer for the apps that read the car's mileage: at each new tenth of a km, else every 30 s. */
    private fun sendOdometer(force: Boolean) {
        if (!odometerRequested) return
        val transport = transportRef.get() ?: return
        val tenths = VehicleSensors.odometerTenths(com.evsuite.hardware.EVHardware.getOdometerKm()?.toDouble()) ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && !VehicleSensors.odometerDue(tenths, odometerSent, now - odometerSentAt)) return
        if (!transport.send(SensorEvent(ODOMETER_SENSOR, VehicleSensors.odometerBatch(tenths)))) return
        // Logged once per session, not the figure: the mileage stays out of the logs.
        if (odometerSent == null) AppLog.i("$TAG odometer tx (sensor 5, for other apps)")
        odometerSent = tenths
        odometerSentAt = now
    }

    /**
     * The battery level and range for the apps that read the car through Android Auto's Car App
     * Library: at once when they change, else every [VehicleSensors.ENERGY_RESEND_MS].
     */
    private fun sendLevel(force: Boolean) {
        if (!levelRequested) return
        val transport = transportRef.get() ?: return
        val snap = Mg4EnergyProvider.snapshot() ?: return
        val energy = VehicleSensors.energy(snap.batteryPercent, snap.rangeKm) ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && !VehicleSensors.energyDue(energy, levelSent, now - levelSentAt)) return
        if (!transport.send(SensorEvent(FUEL_SENSOR, VehicleSensors.energyBatch(energy)))) return
        // One line per new figure, not per repeat.
        if (energy != levelSent) AppLog.i("$TAG battery level tx ${energy.percent}% range ${energy.rangeKm}km (fuel sensor, for other apps)")
        levelSent = energy
        levelSentAt = now
    }

    /** For the debug overlay: the last model sent against the battery's real power. */
    private fun sampleDebugTrip() {
        val settings = App.instance?.let { App.provide(it).settings } ?: return
        if (!settings.mapsModelOverlay) return
        val model = lastModel ?: return
        val snap = Mg4EnergyProvider.snapshot() ?: return
        runCatching {
            MapsModelTrip.sample(SystemClock.elapsedRealtime(), model,
                com.evsuite.hardware.EVHardware.getVehicleSpeedKmh(), com.evsuite.hardware.EVHardware.getCapacityReading().powerW,
                snap.batteryPercent, snap.currentWh, snap.capacityWh)
        }
    }

    /** Sends the model again now, e.g. after test values changed. */
    fun resend() = executor.execute { guarded("resend") { sendNow(force = true) } }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            AppLog.w("$TAG $what failed: ${e.message}")
        }
    }

    private fun tick() {
        sampleDebugTrip()
        guarded("pace") { pace() }
        guarded("arrival") { refreshArrival() }
        guarded("battery level") { sendLevel(force = false) }
        guarded("odometer") { sendOdometer(force = false) }
        if (requestedTypes.isEmpty()) return
        val due = SystemClock.elapsedRealtime() - lastSentElapsed >= INTERVAL_MS
        if (due || !vemEverSent.get()) sendNow(force = !vemEverSent.get())
    }

    /**
     * The consumption learning's air correction for the driver's pace on fast roads: a new one is
     * sent at once, and MG4Link's own arrival figure takes it too.
     */
    private fun pace() {
        val app = App.instance ?: return
        if (!ConsumptionLearning.paceTick(app, SystemClock.elapsedRealtime())) return
        lastModelAt = 0L
        if (requestedTypes.isNotEmpty()) sendNow(force = true)
    }

    /** The consumption learning's corrections to send now; null without them. */
    private fun learned(): Mg4MapsEnergyModel.Learned? =
        App.instance?.let { app -> runCatching { ConsumptionLearning.learned(app) }.getOrNull() }

    /**
     * While guided, the model and the start reserve for the next stop, for MG4Link's own battery at
     * arrival (#92): never Maps' learned model (#114), but the other apps' learning's (OwnLearning),
     * with its live pace correction and speed mix, and the same without it for the learning.
     */
    private fun refreshArrival() {
        val now = SystemClock.elapsedRealtime()
        val meters = com.andrerinas.openheadunit.hud.ArrivalBattery.remaining(now) ?: return
        if (now - arrivalRefreshedAt < ARRIVAL_REFRESH_MS) return
        arrivalRefreshedAt = now
        val snap = Mg4EnergyProvider.snapshot() ?: return
        val variant = variant(snap)
        val app = App.instance
        val learned = app?.let { runCatching { OwnLearning.learned(it) }.getOrNull() }
        // The models ask the car for its climate: built again every minute or when the learning moved.
        val steadyLearned = learned?.copy(live = 1f)
        if (now - ownModelAt > 2 * INTERVAL_MS || steadyLearned != ownLearned || baseModel == null || ownModel == null) {
            val base = buildModel(variant, null, null)
            baseModel = base
            ownModel = if (steadyLearned != null) buildModel(variant, null, steadyLearned) else base
            ownLearned = steadyLearned
            ownModelAt = now
        }
        val base = baseModel!!
        val steady = ownModel!!
        val live = learned?.live ?: 1f
        val model = if (live != 1f) steady.copy(c = steady.c * live) else steady
        DriveStart.heatPump = Mg4MapsEnergyModel.hasHeatPump(variant)
        val baseReserveWh = DriveStart.reserveWh(now, meters / 1000f)
        val reserveWh = OwnLearning.reserveWh(baseReserveWh, learned)
        val mix = app?.let { runCatching { OwnLearning.mix(it) }.getOrNull() }
        val raw = if (learned != null) com.andrerinas.openheadunit.hud.ArrivalBattery.Inputs(base, baseReserveWh) else null
        com.andrerinas.openheadunit.hud.ArrivalBattery.onInputs(
            com.andrerinas.openheadunit.hud.ArrivalBattery.Inputs(model, reserveWh, mix?.toList(), raw, live), now)
        // Figures only, never the place: logs are posted on GitHub.
        MapsEnergyForecast.current(now)?.let { f ->
            val line = MapsEnergyForecast.summary(f, snap.capacityWh)
            if (line != forecastLogged) {
                forecastLogged = line
                AppLog.i("$TAG Maps forecast: $line (battery ${snap.currentWh}/${snap.capacityWh}Wh, reserve ${reserveWh}Wh)")
            }
        }
        val percent = com.andrerinas.openheadunit.hud.ArrivalBattery.percent(now, snap)
        val maps = com.andrerinas.openheadunit.hud.ArrivalBattery.mapsPercent(now, snap.capacityWh) != null
        if (percent != null && percent != arrivalLogged) {
            arrivalLogged = percent
            val seconds = com.andrerinas.openheadunit.hud.ArrivalBattery.remainingSeconds(now)
            AppLog.i("$TAG arrival $percent% at the next stop (${if (maps) "Maps" else "model"}): ${meters / 1000} km in ${seconds?.div(60) ?: "?"} min, " +
                "battery ${"%.1f".format(snap.batteryPercent)}% ${snap.currentWh}/${snap.capacityWh}Wh, reserve ${reserveWh}Wh, " +
                "model A=%.0fN C=%.3f temp=%s climate=%s ac=%s, other apps' learning %s".format(model.a, model.c, model.tempC ?: "-",
                    model.climateOn ?: "-", model.acOn ?: "-",
                    if (learned == null) "off" else "on, mix " + (mix?.joinToString("/") { "%.2f".format(java.util.Locale.US, it) } ?: "-")))
        }
    }

    /** The MG4 version, from the net capacity rather than net x SoH (#22). */
    private fun variant(snap: Mg4EnergyProvider.EnergySnapshot): Mg4Variant =
        App.instance?.let {
            Mg4Variant.resolve(App.provide(it).settings.mg4Variant, (BatteryCapacityResolver.current(it).netKwh * 1000).toInt())
        } ?: Mg4Variant.detect(snap.capacityWh)

    private fun readOutsideTemp(): Float? = runCatching {
        com.evsuite.hardware.saic.SaicClimate.outsideTempCelsius() ?: com.evsuite.hardware.EVHardware.getOutsideTempCelsius()
    }.getOrNull()

    /**
     * MG4Link's consumption model now, the outside temperature held against small changes, with
     * the consumption learning's corrections when it sends some.
     */
    private fun buildModel(variant: Mg4Variant, outsideTemp: Float?, learned: Mg4MapsEnergyModel.Learned?): Mg4MapsEnergyModel.Model {
        val live = (outsideTemp ?: readOutsideTemp())?.takeIf { it in -40f..60f }
        heldTemp = Mg4MapsEnergyModel.heldTemp(heldTemp, live)
        val climate = runCatching { com.evsuite.hardware.saic.SaicClimate.powerOn() }.getOrNull()
        val ac = runCatching { com.evsuite.hardware.saic.SaicClimate.acOn() }.getOrNull()
        return Mg4MapsEnergyModel.build(variant, heldTemp, climate, acOn = ac, learned = learned)
    }

    private fun sendNow(force: Boolean) {
        if (requestedTypes.isEmpty() && !force) return
        val transport = transportRef.get() ?: return
        val snap = Mg4EnergyProvider.snapshot() ?: run {
            // Every second would fill the log; once in a while still shows it is waiting.
            val now = SystemClock.elapsedRealtime()
            if (now - lastSkipLogMs >= SKIP_LOG_EVERY_MS) {
                lastSkipLogMs = now
                AppLog.i("$TAG VEM skip: no battery snapshot yet")
            }
            // Kick a poll so the next 1s tick can send without waiting for the 5s cadence.
            Mg4EnergyProvider.refresh()
            return
        }
        // The version from the net figure, not from snap.capacityWh (net x SoH): a 64 kWh pack at
        // 88 % SoH (54 kWh) is nearer the 51 kWh pack's 49 kWh and was sent as one (#22).
        val variant = variant(snap)
        val outsideTemp = readOutsideTemp()
        // MG4Link's own consumption model, always sent since 2.2.8 (it was an option, on by default),
        // with the consumption learning's corrections when it sends some.
        val learned = learned()
        val model = buildModel(variant, outsideTemp, learned)
        lastModel = model
        lastModelAt = SystemClock.elapsedRealtime()
        // With the consumption model, the energy the start of a drive costs is set aside (#14).
        DriveStart.heatPump = Mg4MapsEnergyModel.hasHeatPump(variant)
        val reserveWh = ConsumptionLearning.reserveWh(DriveStart.reserveWh(SystemClock.elapsedRealtime()), learned)
        val sentWh = StartReserve.sentWh(snap.currentWh, reserveWh)
        val encoded = VehicleEnergyModelEncoder.Snapshot(
            capacityWh = snap.capacityWh,
            currentWh = sentWh,
            rangeMeters = snap.rangeMeters,
            batteryPercent = snap.batteryPercent,
            variant = variant,
            outsideTempC = outsideTemp?.takeIf { it in -40f..60f },
            energyModel = model,
            trueSoc = snap.scale,
        )

        // Prefer whichever the phone started; if none yet but force, try both.
        val types = if (requestedTypes.isNotEmpty()) {
            requestedTypes.toSet()
        } else {
            setOf(23, 25)
        }

        var sentAny = false
        if (23 in types) {
            sentAny = transport.send(VehicleEnergyModelEvent(encoded)) || sentAny
        }
        if (25 in types) {
            sentAny = transport.send(RawVehicleEnergyModelEvent(encoded)) || sentAny
        }

        if (sentAny) {
            lastSentElapsed = SystemClock.elapsedRealtime()
            val previous = lastSent
            lastSent = Sent(sentWh, reserveWh, model, learned?.live ?: 1f,
                if (previous != null && previous.model == model) previous.modelSinceMs else lastSentElapsed)
            vemEverSent.set(true)
            AppLog.i(
                "$TAG vem tx capacity=${snap.capacityWh}Wh current=${snap.currentWh}Wh " +
                    "(sent ${sentWh}Wh, start reserve ${reserveWh}Wh at ${DriveStart.describe()}) " +
                    "range=${snap.rangeKm}km battery=${"%.1f".format(snap.batteryPercent)}% " +
                    (if (snap.scale != null) "(True SOC, car ${"%.1f".format(snap.carPercent)}%) " else "") +
                    "variant=${variant.key} maxDc=${variant.maxDcW / 1000}kW outside=${outsideTemp ?: "-"} types=$types" +
                    model.let { m ->
                        " model A=%.0fN C=%.3f (sent to Maps from the battery side: A=%.0fN C=%.3f) temp=%s climate=%s aux=%s".format(m.a, m.c,
                            m.a / Mg4MapsEnergyModel.DRIVETRAIN, m.c / Mg4MapsEnergyModel.DRIVETRAIN, m.tempC ?: "-", m.climateOn ?: "-",
                            m.aux.joinToString(",") { "${it.first.toInt()}:${it.second}" }) +
                            (if (Mg4MapsEnergyModel.test.active) " TEST ${Mg4MapsEnergyModel.test}" else "") +
                            (learned?.let { k ->
                                " learned rolling=%.3f cold=%.3f air=%.3f heat=%.3f cool=%.3f reserve=%.3f margin=%.2f live=%.2f".format(
                                    java.util.Locale.US, k.rolling, k.cold, k.air, k.heat, k.cool, k.reserve, k.margin, k.live)
                            } ?: "")
                    },
            )
        } else {
            AppLog.i("$TAG vem tx dropped (sensors $types not started or transport not alive)")
        }
    }
}
