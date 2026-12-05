package com.andrerinas.openheadunit.utils

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class NightMode(private val settings: Settings, val hasGPSLocation: Boolean) {
    private val calculator = NightModeCalculator(settings)

    /**
     * Pure sunrise/sunset night state, independent of [Settings.nightMode].
     * Use when a feature needs the astronomical day/night decision without being
     * affected by the user's Android Auto night-mode selection.
     */
    val isSunriseSunsetNight: Boolean
        get() = calculator.current

    var current: Boolean = false
        get()  {
            return when (settings.nightMode){
                Settings.NightMode.AUTO -> com.andrerinas.openheadunit.App.instance
                    ?.let { NightModeManager.autoNight(it, settings) { calculator.current } } ?: calculator.current
                Settings.NightMode.SUN -> calculator.current
                Settings.NightMode.DAY -> false
                Settings.NightMode.NIGHT -> true
                Settings.NightMode.CAR_SIGNAL -> false // Handled directly in NightModeManager
            }
        }

    override fun toString(): String {
        return when (settings.nightMode){
            Settings.NightMode.AUTO -> "NightMode: car or ${calculator.current}"
            Settings.NightMode.SUN -> "NightMode: sun ${calculator.current}"
            Settings.NightMode.DAY -> "NightMode: DAY"
            Settings.NightMode.NIGHT -> "NightMode: NIGHT"
            Settings.NightMode.CAR_SIGNAL -> "NightMode: Car ILL+ signal"
        }
    }

    fun getCalculationInfo(): String {
        return calculator.getCalculationInfo()
    }
}

private class NightModeCalculator(private val settings: Settings) {
    private val twilightCalculator = TwilightCalculator()
    private val format = SimpleDateFormat("HH:mm", Locale.US)

    // The last known location (updated from head unit / phone-forwarded GPS).
    // Shared by both the app theme and the Android Auto night mode Auto/sunrise calculations.
    private fun latitude(): Double = settings.lastKnownLocation.latitude

    private fun longitude(): Double = settings.lastKnownLocation.longitude

    fun getCalculationInfo(): String {
        val time = Calendar.getInstance().time
        twilightCalculator.calculateTwilight(time.time, latitude(), longitude())
        
        val sunrise = if (twilightCalculator.mSunrise > 0) format.format(Date(twilightCalculator.mSunrise)) else "--:--"
        val sunset = if (twilightCalculator.mSunset > 0) format.format(Date(twilightCalculator.mSunset)) else "--:--"
        return "$sunrise - $sunset"
    }

    var current: Boolean = false
        get()  {
            val time = Calendar.getInstance().time
            twilightCalculator.calculateTwilight(time.time, latitude(), longitude())
            return twilightCalculator.mState == TwilightCalculator.NIGHT
        }

    override fun toString(): String {
        val sunrise = if (twilightCalculator.mSunrise > 0) format.format(Date(twilightCalculator.mSunrise)) else "-1"
        val sunset = if (twilightCalculator.mSunset > 0) format.format(Date(twilightCalculator.mSunset)) else "-1"
        val mode = if (twilightCalculator.mState == TwilightCalculator.NIGHT) "NIGHT" else "DAY"
        return String.format(Locale.US, "%s, (%s - %s)", mode, sunrise, sunset)
    }
}