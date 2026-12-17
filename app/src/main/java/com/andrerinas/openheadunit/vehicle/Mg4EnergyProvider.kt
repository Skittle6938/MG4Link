package com.andrerinas.openheadunit.vehicle

import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.FirmwareInfo
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Read-only MG4 bridge for Android Auto VehicleEnergyModel.
 *
 * SoC/range come only from [EVHardware.getBatterySocPercent] /
 * [EVHardware.getRemainingRangeKm] (Saic + CPM in one place). Pack Wh from net × SOH
 * ([BatteryCapacityResolver]).
 */
object Mg4EnergyProvider {
    private const val TAG = "MG4Link"
    private const val POLL_MS = 5_000L
    private const val METER_MS = 1_000L
    private const val DASH_CHECK_MS = 60_000L
    private const val STALE_MS = 3 * 60_000L
    /** Cover SAIC CarService / CPM bind ladder (retries out to 60s). */
    private const val INITIAL_READ_TIMEOUT_MS = 60_000L
    private const val INITIAL_RETRY_MS = 500L

    data class EnergySnapshot(
        val capacityWh: Int,
        val currentWh: Int,
        val rangeMeters: Int,
        /** The battery level shown and sent: MG4Dash's True SOC while its table applies ([scale]), else the car's %. */
        val batteryPercent: Double,
        val rangeKm: Int,
        /** The car's own %, as it reads it. */
        val carPercent: Double = batteryPercent,
        /** MG4Dash's True SOC table the figures are in ([TrueSoc]); null for the car's own %. */
        val scale: TrueSoc.Table? = null,
    )

    @Volatile private var app: Context? = null
    @Volatile private var latest: EnergySnapshot? = null
    @Volatile private var latestMillis = 0L
    @Volatile private var started = false
    @Volatile private var initialized = false
    private var pollFuture: ScheduledFuture<*>? = null
    private var meterFuture: ScheduledFuture<*>? = null
    private var dashMeasures = false
    private var dashCheckedAt = 0L
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "diauto-mg4-energy").apply { isDaemon = true }
    }

    fun available(context: Context): Boolean = carHardwarePresent()

    /** True when car telemetry may be read — independent of the firmware gate. */
    fun carHardwarePresent(): Boolean = true

    @Synchronized
    fun start(context: Context) {
        app = context.applicationContext
        if (started) {
            executor.execute(::poll)
            return
        }
        started = true
        executor.execute {
            // Where the drive is kept, so that the app restarted on the road does not take it for a new one.
            runCatching { DriveStart.store = DriveStartFile(File(context.applicationContext.filesDir, "drive_start")) }
            try {
                EVHardware.init(context.applicationContext)
                initialized = true
                AppLog.i(
                    "$TAG energy start firmware=${FirmwareInfo.getDetectedString()} " +
                        "gen=${FirmwareInfo.getGeneration()} " +
                        "cpm=${EVHardware.isCarPropertyManagerReady()}",
                )
                EVHardware.whenCarPropertyManagerReady {
                    AppLog.i("$TAG CarPropertyManager ready — refreshing SoC/range")
                    refresh()
                }
                EVHardware.whenSaicHubReady {
                    AppLog.i("$TAG SaicHub ready — refreshing SoC/range")
                    refresh()
                }
                runCatching { SharedBattery.sync(context.applicationContext) }
                // MG4Dash's True SOC before the first figures: they are in its scale while it applies.
                runCatching { TrueSoc.watch(context.applicationContext) }
                primeFirstReading()
            } catch (error: Throwable) {
                AppLog.e("$TAG EVHardware init failed; EV energy disabled: ${error.message}")
            }
            if (pollFuture == null) {
                pollFuture = executor.scheduleWithFixedDelay(
                    ::poll, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS,
                )
            }
            if (meterFuture == null) {
                meterFuture = executor.scheduleWithFixedDelay(
                    ::readMeter, METER_MS, METER_MS, TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    fun refresh() {
        if (!started) return
        executor.execute(::poll)
    }

    /** MG4Dash's True SOC turned on or off, or its table moved ([TrueSoc]): new figures, and Maps gets them at once. */
    fun onScaleChanged() {
        if (!started) return
        executor.execute {
            poll()
            Mg4EnergyReporter.resend()
        }
    }

    @Synchronized
    fun stop() {
        pollFuture?.cancel(false)
        pollFuture = null
        meterFuture?.cancel(false)
        meterFuture = null
    }

    fun snapshot(): EnergySnapshot? =
        latest?.takeIf { SystemClock.elapsedRealtime() - latestMillis <= STALE_MS }

    /**
     * One-shot car SoC/range for the Charging info screen.
     * Capacity Wh uses [netCapacityKwh] × [sohPercent] (pending UI values OK).
     */
    fun readCarSnapshot(
        context: Context,
        netCapacityKwh: Float,
        sohPercent: Float,
    ): EnergySnapshot? {
        return runCatching {
            if (!initialized) {
                EVHardware.init(context.applicationContext)
                initialized = true
            }
            val car = EVHardware.getBatterySocPercent()?.toDouble() ?: return null
            val rangeKm = EVHardware.getRemainingRangeKm()
                ?: latest?.rangeKm?.takeIf { it > 0 }
                ?: return null
            if (rangeKm <= 0) return null
            val capacityKwh = (netCapacityKwh * sohPercent / 100f).toDouble().coerceIn(1.0, 200.0)
            val scale = TrueSoc.table
            val percent = scale?.shown(car) ?: car
            val fraction = (percent / 100.0).coerceIn(0.01, 1.0)
            EnergySnapshot(
                capacityWh = (capacityKwh * 1000).roundToInt().coerceAtLeast(1),
                currentWh = (capacityKwh * fraction * 1000).roundToInt().coerceAtLeast(1),
                rangeMeters = (rangeKm * 1000).coerceAtLeast(1),
                batteryPercent = percent,
                rangeKm = rangeKm,
                carPercent = car,
                scale = scale,
            )
        }.getOrNull()
    }

    private fun poll() {
        try {
            pollSafely()
        } catch (error: Throwable) {
            AppLog.e("$TAG telemetry read failed: ${error.message}")
        }
    }

    /** DiAuto's own capacity measurement, every second as MG4 Dash's, unless MG4 Dash has one to read. */
    private fun readMeter() {
        val ctx = app ?: return
        if (!initialized) return
        runCatching {
            val now = SystemClock.elapsedRealtime()
            // When the car was switched on and its temperatures then, for the Maps start reserve.
            DriveStart.onReading(now)
            if (dashCheckedAt == 0L || now - dashCheckedAt >= DASH_CHECK_MS) {
                dashCheckedAt = now
                dashMeasures = Mg4DashBattery.read(ctx)?.measuredKwh != null
                // A battery chosen by hand in MG4 Dash meanwhile becomes this app's choice too.
                runCatching { SharedBattery.sync(ctx) }
                // MG4Dash installed, enabled or disabled meanwhile: its True SOC applies or not.
                runCatching { TrueSoc.refresh(ctx) }
            }
            // Every drive while trips or the consumption learning are on; Maps' forecasts need its range from MG4Link.
            val recording = App.provide(ctx).settings.let {
                (it.tripRecording || it.consumptionLearning || it.otherAppsLearning) && it.batteryForGoogleMaps
            }
            val r = EVHardware.getCapacityReading()
            // Also when MG4 Dash measures (its value is the one used): both are in the log, to compare.
            BatteryCapacityMeter.reading(ctx, r.powerW, r.percent, r.precisePercent, r.plugged, now)
            // Its own guard: a failure there never stops the capacity meter.
            runCatching { SharedBattery.onReading(ctx, r, now) }
            if (recording) TripRecorder.tick(ctx, r, now)
        }
    }

    private fun primeFirstReading() {
        val deadline = SystemClock.elapsedRealtime() + INITIAL_READ_TIMEOUT_MS
        do {
            pollSafely()
            if (latest != null) return
            try {
                Thread.sleep(INITIAL_RETRY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        AppLog.i(
            "$TAG first SoC/range still pending after ${INITIAL_READ_TIMEOUT_MS}ms; " +
                "cpm=${EVHardware.isCarPropertyManagerReady()}; periodic poll continues",
        )
    }

    private fun pollSafely() {
        val ctx = app ?: return
        val settings = App.provide(ctx).settings
        if (!settings.batteryForGoogleMaps) return

        if (!initialized) return

        val percent = EVHardware.getBatterySocPercent()?.toDouble() ?: return
        // Prefer live range; keep last good range so a late range does not block SoC.
        val rangeKm = EVHardware.getRemainingRangeKm()?.takeIf { it > 0 }
            ?: latest?.rangeKm?.takeIf { it > 0 }
            ?: return

        publishFromPercent(settings, percent, rangeKm)
    }

    /**
     * Capacity Wh is net × SOH from [BatteryCapacityResolver] (car, MG4 Dash, default or the
     * driver's values). Live Wh from the car is ignored so Maps SoC stays consistent with it.
     */
    private fun publishFromPercent(
        settings: Settings,
        percent: Double,
        rangeKm: Int,
    ) {
        val capacityKwh = (app?.let { BatteryCapacityResolver.current(it).effectiveKwh }
            ?: settings.batteryEffectiveNetCapacityKwh).toDouble().coerceIn(1.0, 200.0)
        // MG4Dash's True SOC while it applies: the energy left is its share of the capacity.
        val scale = TrueSoc.table
        val shown = scale?.shown(percent) ?: percent
        val fraction = (shown / 100.0).coerceIn(0.01, 1.0)
        publish(
            capacityWh = (capacityKwh * 1000).roundToInt().coerceAtLeast(1),
            currentWh = (capacityKwh * fraction * 1000).roundToInt().coerceAtLeast(1),
            rangeKm = rangeKm,
            batteryPercent = shown,
            carPercent = percent,
            scale = scale,
        )
    }

    private fun publish(
        capacityWh: Int,
        currentWh: Int,
        rangeKm: Int,
        batteryPercent: Double,
        carPercent: Double,
        scale: TrueSoc.Table?,
    ) {
        latest = EnergySnapshot(
            capacityWh = capacityWh,
            currentWh = currentWh,
            rangeMeters = (rangeKm * 1000).coerceAtLeast(1),
            batteryPercent = batteryPercent,
            rangeKm = rangeKm,
            carPercent = carPercent,
            scale = scale,
        )
        latestMillis = SystemClock.elapsedRealtime()
        AppLog.i(
            "$TAG battery ${batteryPercent.roundToInt()}%" +
                (if (scale != null) " true SOC (car ${carPercent.roundToInt()}%)" else "") +
                " range ${rangeKm}km netCap=${capacityWh}Wh (car)",
        )
    }
}
