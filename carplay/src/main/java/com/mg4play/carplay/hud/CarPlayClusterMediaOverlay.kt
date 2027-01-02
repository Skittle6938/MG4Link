package com.mg4play.carplay.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Point
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.evsuite.hardware.saic.SaicMediaPlayer
import com.evsuite.hardware.saic.SaicRadio
import com.mg4play.carplay.Mg4PlaySessionState

/**
 * Displays the current CarPlay Now Playing track inside a `260×260` card on the MG4 instrument
 * cluster (`display 1`), on its media page, while CarPlay owns the car's audio, the car is not in
 * reverse, the screen is on, and no other app holds a media yield.
 *
 * Completely dormant (zero polling, zero `WindowManager` calls, zero bitmap decoding) when no
 * second physical display exists (e.g. SWI69) or when [enabled] returns `false`.
 */
class CarPlayClusterMediaOverlay(
    context: Context,
    private val enabled: () -> Boolean,
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val power = this.context.getSystemService(PowerManager::class.java)
    private var pollAcquired = false

    // Track state (main thread).
    private var song = ""
    private var album = ""
    private var artist = ""
    private var cover: Bitmap? = null
    private var durationMs = 0L
    private var playing = false
    private var positionMs = 0L
    private var positionAtMs = 0L
    private var metadataId = 0
    private var otherSourceActive = false
    private var otherSourceAtMs = 0L
    private var cardDirty = true

    // Car state applied on main thread from IO reads.
    private var tab: Int? = null
    private var tabAtMs = 0L
    private var gearRaw: Int? = null
    private var readPending = false

    // External audio-source probe state (IO thread only).
    private var lastSourceCheckAtMs = 0L
    private var saicServicesConnected = false

    private var windows: WindowManager? = null
    private var card: CarPlayClusterMediaCard? = null
    private var closed = false

    private val yieldListener: () -> Unit = {
        main.post {
            if (!closed) refresh()
        }
    }

    init {
        CarPlayClusterYield.addListener(yieldListener)
    }

    /** Re-evaluates visibility/decoding after a live settings toggle mid-session. */
    fun refreshNow(currentCoverBytes: ByteArray? = null) = main.post {
        if (closed) return@post
        if (enabled() && cover == null && currentCoverBytes != null && currentCoverBytes.isNotEmpty()) {
            val id = ++metadataId
            decodeCoverAsyncIfActive(id, currentCoverBytes)
        }
        cardDirty = true
        refresh()
    }

    /** Updates track metadata (and optional cover art bytes) from iAP2 `NowPlayingUpdate`. */
    fun onMetadata(
        title: String,
        album: String,
        artist: String,
        coverBytes: ByteArray?,
        durationMs: Long,
    ) = main.post {
        if (closed) return@post
        song = title
        this.album = album
        this.artist = artist
        this.durationMs = durationMs.coerceAtLeast(0L)
        cover = null
        cardDirty = true
        val id = ++metadataId
        decodeCoverAsyncIfActive(id, coverBytes)
        refresh()
    }

    /** Updates only the album artwork when iAP2 session-12 File Transfer finishes asynchronously. */
    fun onArtwork(coverBytes: ByteArray?) = main.post {
        if (closed) return@post
        val id = ++metadataId
        if (coverBytes == null || coverBytes.isEmpty()) {
            cover = null
            cardDirty = true
            refresh()
            return@post
        }
        decodeCoverAsyncIfActive(id, coverBytes)
    }

    /** Updates play/pause state and/or elapsed playback timestamp (in seconds). */
    fun onStatus(isPlaying: Boolean?, positionSeconds: Long?) = main.post {
        if (closed) return@post
        val now = SystemClock.elapsedRealtime()
        val wasPlaying = playing
        if (CarPlayClusterPolicy.clearsOtherSource(wasPlaying, isPlaying, otherSourceActive, now - otherSourceAtMs)) {
            otherSourceActive = false
            Log.i(TAG, "CarPlay playback resumed — showing cluster media card again")
        }
        if (isPlaying != null) {
            if (!isPlaying && wasPlaying && positionSeconds == null) {
                positionMs = CarPlayClusterPolicy.positionMs(
                    positionMs,
                    positionAtMs,
                    now,
                    playing = true,
                    durationMs,
                )
                positionAtMs = now
            } else if (isPlaying && !wasPlaying && positionSeconds == null) {
                positionAtMs = now
            }
            playing = isPlaying
        }
        if (positionSeconds != null) {
            positionMs = positionSeconds.coerceAtLeast(0L) * 1_000L
            positionAtMs = now
        }
        cardDirty = true
        refresh()
    }

    /** CarPlay media audio stream started playing: CarPlay owns audio again. */
    fun onPlaybackStarted() = main.post {
        if (closed) return@post
        if (otherSourceActive) {
            otherSourceActive = false
            Log.i(TAG, "CarPlay audio started — showing cluster media card again")
            refresh()
        }
    }

    /** Another audio source took over: hide the card until CarPlay resumes. */
    fun onOtherAudioSource(reason: String = "audio focus loss") = main.post {
        if (closed) return@post
        if (!otherSourceActive) {
            Log.i(TAG, "Hiding cluster media card — another audio source active ($reason)")
        }
        otherSourceActive = true
        otherSourceAtMs = SystemClock.elapsedRealtime()
        refresh()
    }

    /** Clears all Now Playing state and hides the card (called on session end). */
    fun clear() = main.post {
        song = ""
        album = ""
        artist = ""
        cover = null
        playing = false
        durationMs = 0L
        positionMs = 0L
        positionAtMs = 0L
        metadataId++
        otherSourceActive = false
        otherSourceAtMs = 0L
        cardDirty = true
        tab = null
        tabAtMs = 0L
        refresh()
    }

    /** Permanently closes this overlay and releases any shared cluster polling resources. */
    fun close() {
        CarPlayClusterYield.removeListener(yieldListener)
        main.post {
            closed = true
            main.removeCallbacksAndMessages(null)
            hide()
            releasePollIfAcquired()
        }
    }

    private fun decodeCoverAsyncIfActive(expectedId: Int, coverBytes: ByteArray?) {
        if (!enabled() || coverBytes == null || coverBytes.isEmpty()) return
        if (CarPlayClusterPollHub.findClusterDisplay(context) == null) return
        val copy = coverBytes.copyOf()
        ensurePollAcquired()
        CarPlayClusterPollHub.postIo(context) {
            val bitmap = decode(copy)
            main.post {
                if (expectedId == metadataId && !closed) {
                    cover = bitmap
                    cardDirty = true
                    refresh()
                }
            }
        }
    }

    private fun ensurePollAcquired() {
        if (!pollAcquired) {
            pollAcquired = true
            CarPlayClusterPollHub.acquire(context)
        }
    }

    private fun releasePollIfAcquired() {
        readPending = false
        if (pollAcquired) {
            pollAcquired = false
            CarPlayClusterPollHub.release()
        }
    }

    private val tick = Runnable { refresh() }

    private fun refresh() {
        main.removeCallbacks(tick)
        if (closed) return
        val wanted = enabled() &&
            Mg4PlaySessionState.phase != ProjectionCoexistenceContract.PHASE_IDLE &&
            song.isNotEmpty() &&
            !otherSourceActive &&
            CarPlayClusterPollHub.findClusterDisplay(context) != null
        if (!wanted) {
            hide()
            releasePollIfAcquired()
            return
        }

        ensurePollAcquired()
        val now = SystemClock.elapsedRealtime()
        val isPlaying = playing
        val cardShowing = card != null
        val onMediaTab = tab == CarPlayClusterPolicy.TAB_MEDIA
        if (!readPending) {
            readPending = true
            val posted = CarPlayClusterPollHub.postIo(context) {
                val snap = CarPlayClusterPollHub.readSnapshot(context)
                val newTab = snap.tab
                val newTabAt = snap.tabAtMs
                val newGear = snap.gearRaw
                val checkSource = !isPlaying &&
                    (cardShowing || onMediaTab || newTab == CarPlayClusterPolicy.TAB_MEDIA)
                val detectedReason = if (checkSource) {
                    detectOtherAudioSourceIfDue(force = !cardShowing)
                } else {
                    null
                }
                main.post {
                    readPending = false
                    if (closed) return@post
                    tab = newTab
                    if (newTab != null) tabAtMs = newTabAt
                    gearRaw = newGear
                    if (detectedReason != null && !playing) {
                        if (!otherSourceActive) {
                            Log.i(TAG, "Hiding cluster media card — another audio source active ($detectedReason)")
                        }
                        otherSourceActive = true
                        otherSourceAtMs = SystemClock.elapsedRealtime()
                        refresh()
                    }
                }
            }
            if (!posted) readPending = false
        }

        val show = !CarPlayClusterYield.active(CarPlayClusterYield.Page.MEDIA, now) &&
            CarPlayClusterPolicy.mediaVisible(
                enabled = true,
                hasTrack = true,
                otherSourceActive = otherSourceActive,
                tab = tab,
                tabAgeMs = now - tabAtMs,
                gearRaw = gearRaw,
                screenOn = power?.isInteractive != false,
            )
        if (show) {
            if (card == null) {
                show()
                cardDirty = true
            }
            if (playing || cardDirty) {
                card?.bind(
                    song = song,
                    from = album,
                    by = artist,
                    cover = cover,
                    positionMs = CarPlayClusterPolicy.positionMs(
                        positionMs,
                        positionAtMs,
                        now,
                        playing,
                        durationMs,
                    ),
                    durationMs = durationMs,
                )
                cardDirty = false
            }
        } else {
            hide()
        }
        main.postDelayed(tick, if (playing) TICK_MS else PAUSED_TICK_MS)
    }

    private fun ensureSaicServicesConnected() {
        if (saicServicesConnected) return
        saicServicesConnected = true
        runCatching { SaicRadio.connect(context) }
        runCatching { SaicMediaPlayer.connectStatus(context) }
    }

    /** IO thread only. Returns a short reason when another audio source is active, or null. */
    private fun detectOtherAudioSourceIfDue(force: Boolean): String? {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSourceCheckAtMs < OTHER_SOURCE_CHECK_MS) return null
        lastSourceCheckAtMs = now
        if (Mg4PlaySessionState.phase == ProjectionCoexistenceContract.PHASE_IDLE) {
            return "session idle"
        }
        ensureSaicServicesConnected()

        val radioPlaying = runCatching { SaicRadio.isPlaying() }.getOrNull()
        val carSource = readCarSource()
        val otherSession = findOtherPlayingSession()
        if (!CarPlayClusterPolicy.otherSourceDetected(radioPlaying, carSource, otherSession != null)) {
            return null
        }
        return when {
            radioPlaying == true -> "SAIC radio"
            CarPlayClusterPolicy.isOtherCarSource(carSource) -> "car source $carSource"
            otherSession != null -> "media session $otherSession"
            else -> "other source"
        }
    }

    private fun readCarSource(): Int? {
        runCatching { SaicMediaPlayer.currentSourceOrNull() }.getOrNull()?.let { return it }
        val am = runCatching {
            SaicCarAudioSource.audioManagerFor(context, SaicCarAudioSource.PKG_ALLGO_CARPLAY)
        }.getOrNull() ?: return null
        return runCatching {
            val current = SaicCarAudioSource.readCurrentSourceType(am)
            val last = if (current == null) SaicCarAudioSource.readLastSource(am) else null
            resolveCarSource(current, last, Mg4PlaySessionState.phase)
        }.getOrNull()
    }

    private fun findOtherPlayingSession(): String? {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return null
        val sessions = try {
            manager.getActiveSessions(null)
        } catch (_: SecurityException) {
            return null
        } catch (_: Exception) {
            return null
        }
        val ownPkg = context.packageName
        for (controller in sessions) {
            val isPlaying = controller.playbackState?.state == PlaybackState.STATE_PLAYING
            val pkg = controller.packageName
            if (CarPlayClusterPolicy.isOtherPlayingSession(pkg, isPlaying, ownPkg)) {
                return pkg
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun show() {
        val display = CarPlayClusterPollHub.findClusterDisplay(context) ?: return
        val size = Point().also { display.getRealSize(it) }
        val bounds = CarPlayClusterPolicy.bounds(size.x, size.y)
        val x = bounds[0]
        val y = bounds[1]
        val side = bounds[2]
        if (side == 0) return
        try {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java) ?: return
            val newCard = CarPlayClusterMediaCard(displayContext, side)
            val params = WindowManager.LayoutParams(
                side,
                side,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
                title = "MG4Play cluster media"
            }
            wm.addView(newCard.view, params)
            windows = wm
            card = newCard
            Log.i(TAG, "Cluster media card shown on display ${display.displayId} ${size.x}x${size.y} at $x,$y side $side")
        } catch (e: Exception) {
            Log.w(TAG, "Cannot show cluster media card: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun hide() {
        val view = card?.view ?: return
        runCatching { windows?.removeViewImmediate(view) }
        card = null
        windows = null
        Log.i(TAG, "Cluster media card hidden")
    }

    private fun decode(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= CarPlayClusterPolicy.MAX_SIDE) {
                sample *= 2
            }
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }
    } catch (_: Exception) {
        null
    }

    internal companion object {
        private const val TAG = "MG4PlayClusterMedia"
        private const val TICK_MS = 250L
        private const val PAUSED_TICK_MS = 500L
        private const val OTHER_SOURCE_CHECK_MS = 1_000L

        /**
         * Resolves the effective car audio source from live `currentSource` and sticky `lastSource`.
         * Never lets a stale `lastSource == 50` (CarPlay from a previous drive) keep the cluster
         * media overlay alive while [phase] is [ProjectionCoexistenceContract.PHASE_IDLE].
         */
        internal fun resolveCarSource(
            currentSource: Int?,
            lastSource: Int?,
            phase: String = Mg4PlaySessionState.phase,
        ): Int? {
            if (currentSource != null) return currentSource
            if (
                lastSource == SaicCarAudioSource.SRC_CARPLAY &&
                phase == ProjectionCoexistenceContract.PHASE_IDLE
            ) {
                return null
            }
            return lastSource
        }
    }
}
