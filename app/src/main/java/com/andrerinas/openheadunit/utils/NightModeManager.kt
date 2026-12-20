package com.andrerinas.openheadunit.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.location.LocationHolder
import java.util.Calendar

class NightModeManager(
    private val context: Context,
    private val settings: Settings,
    private val onUpdate: (Boolean) -> Unit
) {

    private var nightModeCalculator = NightMode(settings, false)
    
    // State
    private var lastEmittedValue: Boolean? = null
    private var isCarSignalObserverRegistered = false
    private var isCarSkinObserverRegistered = false
    
    private val handler = Handler(Looper.getMainLooper())

    // Debouncing
    private var pendingValue: Boolean? = null
    private val debounceRunnable = Runnable {
        pendingValue?.let { newValue ->
            if (lastEmittedValue != newValue) {
                lastEmittedValue = newValue
                onUpdate(newValue)
            }
        }
    }

    // Car ILL+ is a binary signal already debounced by the car hardware, so emit
    // immediately instead of going through the 2s debounce.
    private val carSignalObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    // The car's own day/night skin (headlights or its night-mode setting): follow it at once.
    private val carSkinObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    // MG4Dash's own light or dark theme: both switch at the same moment.
    private val dashThemeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (settings.nightMode == Settings.NightMode.AUTO) update(debounce = false)
        }
    }

    // The car's lights have no change callback here: read them every few seconds, as MG4Dash does.
    private val lightsPoll = object : Runnable {
        override fun run() {
            update(debounce = false)
            handler.postDelayed(this, LIGHTS_POLL_MS)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == LocationUpdateIntent.action) {
                nightModeCalculator = NightMode(settings, true)
            }
            update()
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(LocationUpdateIntent.action)
        }
        
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        
        context.contentResolver.registerContentObserver(
            SystemSettings.Global.getUriFor(Mg4DashContract.GLOBAL_THEME), false, dashThemeObserver)

        // Initial setup of observers based on current settings
        refreshListeners()

        // Initial update immediately
        // Reset lastEmittedValue to ensure initial state is sent
        lastEmittedValue = null
        update(debounce = false)
    }

    fun stop() {
        try { context.unregisterReceiver(receiver) } catch (e: Exception) {}
        context.contentResolver.unregisterContentObserver(dashThemeObserver)
        if (isCarSignalObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSignalObserver)
            isCarSignalObserverRegistered = false
        }
        if (isCarSkinObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSkinObserver)
            isCarSkinObserverRegistered = false
        }
        handler.removeCallbacks(debounceRunnable)
        handler.removeCallbacks(lightsPoll)
    }

    fun resendCurrentState() {
        // Force a fresh check and SEND even if value hasn't changed (e.g. new connection)
        nightModeCalculator = NightMode(settings, true)

        refreshListeners()
        lastEmittedValue = null // Invalidate cache to force emission
        update(debounce = false)
    }

    private fun refreshListeners() {
        // 1. Car Headlight Signal Observer (Settings.System.car_mode: 0 = day, 1 = night)
        if (settings.nightMode == Settings.NightMode.CAR_SIGNAL) {
            if (!isCarSignalObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor("car_mode"),
                    false,
                    carSignalObserver
                )
                isCarSignalObserverRegistered = true
            }
        } else {
            if (isCarSignalObserverRegistered) {
                context.contentResolver.unregisterContentObserver(carSignalObserver)
                isCarSignalObserverRegistered = false
            }
        }

        // 2. The car's lights, for Auto (Like the car)
        handler.removeCallbacks(lightsPoll)
        if (settings.nightMode == Settings.NightMode.AUTO) handler.postDelayed(lightsPoll, LIGHTS_POLL_MS)

        // 3. The car's day/night skin, for Auto on cars that have one
        if (settings.nightMode == Settings.NightMode.AUTO && carSkinNight(context) != null) {
            if (!isCarSkinObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor(CAR_SKIN_KEY), false, carSkinObserver
                )
                isCarSkinObserverRegistered = true
            }
        } else if (isCarSkinObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSkinObserver)
            isCarSkinObserverRegistered = false
        }
    }

    companion object {
        /**
         * The MG4's day/night skin, written by the car's CarAdapterService (AutoSkinObserver) from
         * its night-mode setting and the headlights: 0 = dark, 1 = light. The launcher, top bar
         * and the stock Android Auto follow it. Read at start too, so a car started with the
         * lights already on comes up dark.
         */
        const val CAR_SKIN_KEY = "SKIN_THEME_CONFIG"
        private const val LIGHTS_POLL_MS = 3_000L

        /**
         * Like the car: the lights first (the skin can be pinned to dark or light in the car's
         * settings and then never follows them), then the car's skin, else null.
         */
        fun carNight(context: Context): Boolean? =
            try { com.evsuite.hardware.EVHardware.getLightsOn() } catch (_: Throwable) { null }
                ?: carSkinNight(context)

        /**
         * MG4Dash's theme when it is installed and enabled (one fixed to light or dark included):
         * true in dark, false in light, null without it or when it does not say.
         */
        fun dashNight(context: Context): Boolean? = try {
            if (!context.packageManager.getApplicationInfo(Mg4DashContract.MG4DASH_PACKAGE, 0).enabled) null
            else Mg4DashContract.themeNight(
                SystemSettings.Global.getString(context.contentResolver, Mg4DashContract.GLOBAL_THEME))
        } catch (_: Exception) {
            null
        }

        /**
         * Like the car: MG4Dash's theme first, which already follows the lights. Without it,
         * dark when the car's lights are on, and also from sunset to sunrise (as MG4Dash does), so stopping with the lights off at night stays dark. The sun only counts
         * with a real position; without the car's lights at all, the sun decides alone.
         */
        fun autoNight(context: Context, settings: Settings, sunNight: () -> Boolean): Boolean {
            dashNight(context)?.let { return it }
            val car = carNight(context) ?: return sunNight()
            return car || (settings.hasSunriseLocation && sunNight())
        }

        /** True at night, false by day, null on a head unit without the key. */
        fun carSkinNight(context: Context): Boolean? = try {
            SystemSettings.System.getInt(context.contentResolver, CAR_SKIN_KEY) == 0
        } catch (_: Exception) {
            null
        }
    }

    // Made public so Service can force an update
    fun update(debounce: Boolean = true) {
        var isNight = false

        when (settings.nightMode) {
            Settings.NightMode.CAR_SIGNAL -> {
                // Many Chinese aftermarket head units (e.g. OLEDPRO) expose the car's
                // ILL+ headlight signal as Settings.System.car_mode (0 = day, 1 = night).
                val carMode = try {
                    SystemSettings.System.getInt(context.contentResolver, "car_mode")
                } catch (_: Exception) { -1 }
                if (carMode >= 0) {
                    isNight = carMode != 0
                    AppLog.d("NightModeManager: CAR_SIGNAL car_mode=$carMode isNight=$isNight")
                } else {
                    AppLog.w("NightModeManager: CAR_SIGNAL key 'car_mode' not present; keeping previous state")
                    isNight = lastEmittedValue ?: false
                }
            }
            // Auto follows the car's own day/night skin where there is one.
            Settings.NightMode.AUTO -> {
                isNight = autoNight(context, settings) { nightModeCalculator.isSunriseSunsetNight }
            }
            // Delegate to standard calculator for other modes (Sun, Day, Night)
            else -> {
                // Ensure calculator has latest settings reference/values
                isNight = nightModeCalculator.current
            }
        }

        // Apply
        val wait = NightHold.waitMs(settings.nightMode, lastEmittedValue, debounce,
            dash = settings.nightMode == Settings.NightMode.AUTO && dashNight(context) != null)
        if (wait > 0) {
            if (isNight == lastEmittedValue) {
                // Back as it was before the wait ended (a bridge, a short tunnel): nothing changes.
                pendingValue = null
                handler.removeCallbacks(debounceRunnable)
            } else if (pendingValue != isNight) {
                pendingValue = isNight
                handler.removeCallbacks(debounceRunnable)
                handler.postDelayed(debounceRunnable, wait)
            }
        } else {
            // Immediate update
            handler.removeCallbacks(debounceRunnable) // Cancel any pending debounce
            pendingValue = null
            if (lastEmittedValue != isNight) {
                lastEmittedValue = isNight
                onUpdate(isNight)
            }
        }
    }

    /** How long a new day/night value must hold before it applies. */
    object NightHold {
        /** Like the car: the lights must stay on or off this long, as MG4Dash does (no flicker under a bridge). */
        const val CAR_MS = 5_000L
        /** The other modes, on a clock tick or a new position, as before. */
        const val SENSOR_MS = 2_000L

        /**
         * 0 applies at once: the first value, the signals the car already debounces, and [dash],
         * MG4Dash's theme, which has already waited its own 5 s.
         */
        fun waitMs(mode: Settings.NightMode, lastEmitted: Boolean?, debounce: Boolean, dash: Boolean = false): Long = when {
            lastEmitted == null || dash -> 0L
            mode == Settings.NightMode.AUTO -> CAR_MS
            debounce -> SENSOR_MS
            else -> 0L
        }
    }

}