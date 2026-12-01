package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.utils.AppLog

/**
 * The sample rate the guidance voice (navigation prompts, the assistant's answers) is asked for.
 *
 * The car's own Android Auto announces its guidance sink at 48 kHz mono and plays what the phone
 * sends as it comes, with no processing. Announced at 16 kHz, the phone cuts everything above
 * 8 kHz: prompts sound muffled next to the car's own app, whatever is rebuilt afterwards (#85).
 *
 * System sounds stay at 16 kHz. Both sinks were announced at 48 kHz once and the phone no longer
 * connected (2.1.0-beta9/10, 2026-10-28); the car's own app announces no system-sound sink at all.
 */
object GuidanceRate {
    const val HIGH = 48_000
    const val STANDARD = 16_000

    /** Sessions in a row that may end without the guidance channel before 48 kHz is given up. */
    const val LIMIT = 2

    /** The rate to announce: 48 kHz unless the driver said no or the phone refused it twice. */
    fun declared(highQuality: Boolean, refusals: Int): Int =
        if (highQuality && refusals < LIMIT) HIGH else STANDARD

    /**
     * The refusals in a row to keep after a session.
     *
     * A phone opens every channel it accepts right after the service discovery. One that ends a
     * session without opening the guidance channel announced at 48 kHz would leave Android Auto
     * unusable or silent: two such sessions in a row go back to 16 kHz. Back there, a session that
     * works keeps it; one that ends the same way shows the rate was not the cause, and 48 kHz is
     * tried again.
     */
    fun next(previous: Int, declaredRate: Int, channelOpened: Boolean): Int = when {
        declaredRate == HIGH && channelOpened -> 0
        declaredRate == HIGH -> previous + 1
        !channelOpened -> 0
        else -> previous
    }

    @Volatile private var sessionRate: Int? = null
    @Volatile private var opened = false
    @Volatile private var trackLogged = false

    /** The guidance sink was announced to the phone at [rate]; a new session starts here. */
    fun onDeclared(rate: Int) {
        sessionRate = rate
        opened = false
        trackLogged = false
    }

    /** The first voice of the session plays: the rate its track was opened at, once in the log. */
    fun onTrackOpened(rate: Int) {
        if (trackLogged) return
        trackLogged = true
        GuidanceLog.i("first voice of the session, track opened at $rate Hz")
    }

    /** The phone opened the guidance channel: it accepted what was announced. */
    fun onChannelOpened() {
        if (!opened && sessionRate != null) GuidanceLog.i("the phone opened the guidance channel")
        opened = true
    }

    /**
     * The refusals to keep now that the session has ended, or null when it announced no guidance
     * sink (ended before the service discovery, or audio sinks are off).
     */
    fun endSession(previous: Int): Int? {
        val rate = sessionRate ?: return null
        sessionRate = null
        val refusals = next(previous, rate, opened)
        GuidanceLog.i("session ended: $rate Hz, channel opened=$opened, refusals $previous -> $refusals")
        return refusals
    }
}

/**
 * The guidance voice's few key facts (the rate announced, whether the phone took it, the track
 * opened), in logcat as well as the app's log: the app's log is off by default, and these lines
 * tell a phone that refuses 48 kHz from a voice that is only quiet. No personal data.
 */
object GuidanceLog {
    const val TAG = "MG4LinkVoice"

    fun i(message: String) {
        android.util.Log.i(TAG, message)
        AppLog.i("[Voice] $message")
    }
}
