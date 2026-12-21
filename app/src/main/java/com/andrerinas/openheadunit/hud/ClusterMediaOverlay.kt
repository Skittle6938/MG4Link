package com.andrerinas.openheadunit.hud

import android.content.Context
import android.content.ServiceConnection
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.evsuite.hardware.saic.SaicMediaPlayer
import com.evsuite.hardware.saic.SaicRadio

/**
 * Shows the current Android Auto track in the instrument cluster (#76, #117), on its media page.
 *
 * The cluster is the car's second Android display: a window is added there, in the free area right
 * of the dials, while the cluster shows its media page, Android Auto owns the audio (playing or
 * paused until another source takes over), the car is not in reverse and the screen is on (see
 * [ClusterMediaPolicy]). Off unless the experimental setting is on.
 *
 * Main thread for the window; car reads, external-source checks and cover decoding on their own thread.
 */
internal class ClusterMediaOverlay(
    context: Context,
    private val enabled: () -> Boolean,
    private val musicViaBluetooth: () -> Boolean = { false },
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("cluster-media").also { it.start() }
    private val io = Handler(thread.looper)
    private val displays = this.context.getSystemService(DisplayManager::class.java)
    private val power = this.context.getSystemService(PowerManager::class.java)
    private val tabReader = ClusterTabReader(this.context)

    // Track state, main thread.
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

    // Car state, applied atomically on the main thread from IO reads.
    private var tab: Int? = null
    private var tabAtMs = 0L
    private var gearRaw: Int? = null
    private var readPending = false

    // External-source probe state, IO thread only.
    private var lastSourceCheckAtMs = 0L
    private var saicServicesConnected = false

    private var windows: WindowManager? = null
    private var card: ClusterMediaCard? = null
    private var closed = false

    fun onMetadata(title: String, from: String, by: String, coverBytes: ByteArray?, durationSeconds: Long) = main.post {
        if (closed) return@post
        song = title
        album = from
        artist = by
        durationMs = durationSeconds * 1000
        cover = null
        cardDirty = true
        val id = ++metadataId
        if (enabled() && coverBytes != null && coverBytes.isNotEmpty()) io.post {
            val bitmap = decode(coverBytes)
            main.post {
                if (id == metadataId && !closed) {
                    cover = bitmap
                    cardDirty = true
                    refresh()
                }
            }
        }
        refresh()
    }

    fun onStatus(isPlaying: Boolean?, positionSeconds: Long?) = main.post {
        if (closed) return@post
        val now = SystemClock.elapsedRealtime()
        val wasPlaying = playing
        if (ClusterMediaPolicy.clearsOtherSource(wasPlaying, isPlaying, otherSourceActive, now - otherSourceAtMs)) {
            otherSourceActive = false
            AppLog.i("ClusterMedia: Android Auto playback resumed — showing card again")
        }
        if (isPlaying != null) {
            if (!isPlaying && wasPlaying && positionSeconds == null) {
                // Freeze the bar at the current interpolated position when pausing without a timestamp.
                positionMs = ClusterMediaPolicy.positionMs(positionMs, positionAtMs, now, playing = true, durationMs)
                positionAtMs = now
            } else if (isPlaying && !wasPlaying && positionSeconds == null) {
                positionAtMs = now
            }
            playing = isPlaying
        }
        if (positionSeconds != null) {
            positionMs = positionSeconds * 1000
            positionAtMs = now
        }
        cardDirty = true
        refresh()
    }

    /** Wi-Fi media audio track started playing: Android Auto owns the audio again. */
    fun onPlaybackStarted() = main.post {
        if (closed) return@post
        if (otherSourceActive) {
            otherSourceActive = false
            AppLog.i("ClusterMedia: Android Auto audio started — showing card again")
            refresh()
        }
    }

    /** Another audio source took over: hide the card until Android Auto plays again. */
    fun onOtherAudioSource(reason: String = "audio focus loss") = main.post {
        if (closed) return@post
        if (!otherSourceActive) {
            AppLog.i("ClusterMedia: hiding card — another audio source active ($reason)")
        }
        otherSourceActive = true
        otherSourceAtMs = SystemClock.elapsedRealtime()
        refresh()
    }

    /** The session ended: nothing plays any more. */
    fun clear() = main.post {
        song = ""; album = ""; artist = ""; cover = null; playing = false
        durationMs = 0L; positionMs = 0L; positionAtMs = 0L; metadataId++
        otherSourceActive = false; otherSourceAtMs = 0L; cardDirty = true
        tab = null; tabAtMs = 0L
        refresh()
    }

    fun close() = main.post {
        closed = true
        main.removeCallbacksAndMessages(null)
        hide()
        io.post { tabReader.close(); thread.quitSafely() }
    }

    private val tick = Runnable { refresh() }

    private fun refresh() {
        main.removeCallbacks(tick)
        if (closed) return
        val wanted = enabled() && song.isNotEmpty() && !otherSourceActive
        if (!wanted) {
            hide()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val isPlaying = playing
        val cardShowing = card != null
        val onMediaTab = tab == ClusterMediaPolicy.TAB_MEDIA
        if (!readPending) {
            readPending = true
            val btMusic = musicViaBluetooth()
            io.post {
                val newTab = tabReader.read()
                val newTabAt = if (newTab != null) SystemClock.elapsedRealtime() else 0L
                val newGear = runCatching { com.evsuite.hardware.EVHardware.getGearRaw() }.getOrNull()
                // Only probe external audio sources while paused and shown (or right as the media tab opens).
                val checkSource = !isPlaying && (cardShowing || onMediaTab || newTab == ClusterMediaPolicy.TAB_MEDIA)
                val detectedReason = if (checkSource) detectOtherAudioSourceIfDue(btMusic, force = !cardShowing) else null
                main.post {
                    readPending = false
                    if (closed) return@post
                    tab = newTab
                    if (newTab != null) tabAtMs = newTabAt
                    gearRaw = newGear
                    if (detectedReason != null && !playing) {
                        if (!otherSourceActive) {
                            AppLog.i("ClusterMedia: hiding card — another audio source active ($detectedReason)")
                        }
                        otherSourceActive = true
                        otherSourceAtMs = SystemClock.elapsedRealtime()
                        refresh()
                    }
                }
            }
        }
        val show = !ClusterYield.active(ClusterYield.Page.MEDIA, now) &&
            ClusterMediaPolicy.visible(true, true, otherSourceActive, tab, now - tabAtMs, gearRaw, power?.isInteractive != false)
        if (show) {
            if (card == null) {
                show()
                cardDirty = true
            }
            // In pause, bind once and leave the progress bar frozen until state or metadata changes.
            if (playing || cardDirty) {
                card?.bind(
                    song, album, artist, cover,
                    ClusterMediaPolicy.positionMs(positionMs, positionAtMs, now, playing, durationMs),
                    durationMs,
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
        try { SaicRadio.connect(context) } catch (_: Exception) {}
        try { SaicMediaPlayer.connectStatus(context) } catch (_: Exception) {}
    }

    /** IO thread only. Returns a short reason when another audio source is active, or null. */
    private fun detectOtherAudioSourceIfDue(btMusic: Boolean, force: Boolean): String? {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSourceCheckAtMs < OTHER_SOURCE_CHECK_MS) return null
        lastSourceCheckAtMs = now
        ensureSaicServicesConnected()

        val radioPlaying = runCatching { SaicRadio.isPlaying() }.getOrNull()
        val carSource = readCarSource()
        val otherSession = findOtherPlayingSession(btMusic)
        if (!ClusterMediaPolicy.otherSourceDetected(radioPlaying, carSource, otherSession != null, btMusic)) {
            return null
        }
        return when {
            radioPlaying == true -> "SAIC radio"
            ClusterMediaPolicy.isOtherCarSource(carSource, btMusic) -> "car source $carSource"
            otherSession != null -> "media session $otherSession"
            else -> "other source"
        }
    }

    private fun readCarSource(): Int? {
        runCatching { SaicMediaPlayer.currentSourceOrNull() }.getOrNull()?.let { return it }
        val am = runCatching { SaicCarAudioSource.audioManager(context) }.getOrNull() ?: return null
        return runCatching {
            SaicCarAudioSource.readCurrentSourceType(am) ?: SaicCarAudioSource.readLastSource(am)
        }.getOrNull()
    }

    private fun findOtherPlayingSession(btMusic: Boolean): String? {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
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
            if (ClusterMediaPolicy.isOtherPlayingSession(pkg, isPlaying, ownPkg, btMusic)) {
                return pkg
            }
        }
        return null
    }

    private fun clusterDisplay(): Display? {
        var other: Display? = null
        for (display in displays?.displays.orEmpty()) {
            if (display.displayId == Display.DEFAULT_DISPLAY || !display.isValid) continue
            val type = runCatching { Display::class.java.getMethod("getType").invoke(display) as Int }.getOrNull()
            if (type != null && type != 1 && type != 2) continue // built-in or HDMI, not virtual
            if (display.displayId == 1) return display
            if (type != null && other == null) other = display
        }
        return other
    }

    private fun show() {
        val display = clusterDisplay() ?: return
        val size = Point().also { display.getRealSize(it) }
        val (x, y, side) = ClusterMediaPolicy.bounds(size.x, size.y).let { Triple(it[0], it[1], it[2]) }
        if (side == 0) return
        try {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java)
            val newCard = ClusterMediaCard(displayContext, side)
            val params = WindowManager.LayoutParams(side, side,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x; this.y = y
                title = "MG4Link cluster media"
            }
            wm.addView(newCard.view, params)
            windows = wm
            card = newCard
            AppLog.i("ClusterMedia: card shown on display ${display.displayId} ${size.x}x${size.y} at $x,$y side $side")
        } catch (e: Exception) {
            AppLog.w("ClusterMedia: cannot show the card: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun hide() {
        val view = card?.view ?: return
        runCatching { windows?.removeViewImmediate(view) }
        card = null
        windows = null
        AppLog.i("ClusterMedia: card hidden")
    }

    private fun decode(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ClusterMediaPolicy.MAX_SIDE) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val TICK_MS = 250L
        /** Slower cadence in pause (still below [ClusterMediaPolicy.TAB_FRESH_MS]) to watch tab & gear. */
        const val PAUSED_TICK_MS = 500L
        /** Throttle external audio source IPC checks while paused on the media page. */
        const val OTHER_SOURCE_CHECK_MS = 1_000L
    }
}

/**
 * Reads the cluster's page through the car service, without changing anything: the vendor
 * instrument cluster manager first, then the generic property manager. Reflection, as android.car
 * is only on the car. IO thread only.
 */
internal class ClusterTabReader(private val context: Context) {
    private var car: Any? = null
    private var cluster: Any? = null
    private var properties: Any? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) { cluster = null; properties = null }
        override fun onServiceDisconnected(name: ComponentName?) { cluster = null; properties = null }
    }

    fun read(): Int? = try {
        val c = car ?: Class.forName("android.car.Car").let { type ->
            val created = type.getMethod("createCar", Context::class.java, ServiceConnection::class.java)
                .invoke(null, context, connection) ?: return null
            type.getMethod("connect").invoke(created)
            created
        }.also { car = it }
        val manager = c.javaClass.getMethod("getCarManager", String::class.java)
        if (cluster == null) cluster = runCatching { manager.invoke(c, "vendorinstrumentcluster") }.getOrNull()
        readFrom(cluster, vendor = true) ?: run {
            if (properties == null) properties = runCatching { manager.invoke(c, "property") }.getOrNull()
            readFrom(properties, vendor = false)
        }
    } catch (e: Throwable) {
        null
    }

    private fun readFrom(manager: Any?, vendor: Boolean): Int? {
        manager ?: return null
        for (area in if (vendor) intArrayOf(0) else intArrayOf(0x1000000, 0)) {
            try {
                var value: Any? = if (vendor)
                    manager.javaClass.getMethod("getGlobalProperty", Class::class.java, Int::class.javaPrimitiveType)
                        .invoke(manager, Integer::class.java, ClusterMediaPolicy.TAB_PROPERTY)
                else manager.javaClass.getMethod("getProperty", Class::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(manager, Integer::class.java, ClusterMediaPolicy.TAB_PROPERTY, area)
                val raw = value
                if (raw != null && raw !is Int) {
                    val status = runCatching { raw.javaClass.getMethod("getStatus").invoke(raw) as? Int }.getOrNull()
                    if (status != null && status != 0) continue
                    value = raw.javaClass.getMethod("getValue").invoke(raw)
                }
                if (value is Int && value in 0..7) return value
            } catch (_: Exception) { }
        }
        return null
    }

    fun close() {
        runCatching { car?.javaClass?.getMethod("disconnect")?.invoke(car) }
        car = null; cluster = null; properties = null
    }
}
