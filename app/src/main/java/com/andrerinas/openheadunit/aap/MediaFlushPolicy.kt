package com.andrerinas.openheadunit.aap

/**
 * Coordinates media-track flush timing between explicit user controls (skip / pause) and
 * playback-status transitions reported by the phone, preventing duplicate flushes on a single
 * track skip and ignoring transient `isPlaying=false` flickers.
 */
object MediaFlushPolicy {
    const val TRACK_SKIP_FLUSH_DELAY_MS = 250L
    const val STATUS_PAUSE_DEBOUNCE_MS = 200L
    const val STATUS_FLUSH_COOLDOWN_MS = 600L
    const val NEVER_FLUSHED = Long.MIN_VALUE

    fun shouldFlushForTrackSkip(triggerAtMs: Long, lastFlushAtMs: Long): Boolean =
        lastFlushAtMs < triggerAtMs

    fun shouldFlushForPlaybackStatusPause(nowMs: Long, lastFlushAtMs: Long): Boolean =
        lastFlushAtMs == NEVER_FLUSHED || nowMs - lastFlushAtMs >= STATUS_FLUSH_COOLDOWN_MS
}
