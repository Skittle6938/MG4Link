package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Common
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.utils.AppLog

/**
 * The instrument cluster display Android Auto draws a reduced map for (#77), declared for the
 * tile another app lends ([ProjectionTileService], [ClusterVideo]), for the car's own cluster, or
 * in test mode as a probe.
 *
 * Declares an H.264 sink marked as a cluster display, at the tile's exact size
 * ([ClusterGeometry]), and records what the phone does with it: whether it opens the channel, sets
 * the sink up, starts it, sends a codec configuration and frames, and at which rate. The answer is
 * the `[ClusterProbe]` summary in the log at the end of the session; "declared, never opened"
 * means the phone does not offer a cluster stream to this head unit.
 */
object ClusterSinkProbe {

    /** First channel id the head unit does not use (see protocol/Channel). */
    const val CHANNEL = 14
    /**
     * The cluster display's input source: the phone refuses a display without one ("No input for
     * display 1", Android Auto's own log, 2026-11-29). D-pad keys only, as aa-proxy-rs gives its
     * cluster displays; their binding request is accepted, nothing is ever sent.
     */
    const val INPUT_CHANNEL = 15
    private val CLUSTER_KEYCODES = listOf(19, 20, 21, 22, 23)
    private const val FIELD_INPUT_DISPLAY_ID = 5

    fun owns(channel: Int) = channel == CHANNEL || channel == INPUT_CHANNEL
    private const val MAIN_VIDEO_CHANNEL = 2

    private const val DISPLAY_ID = 1
    const val DISPLAY_TYPE_CLUSTER = 1
    const val DISPLAY_TYPE_AUXILIARY = 2
    private const val KEYCODE_NAVIGATION = 65538
    private const val LIVE_UI_REPLY_FALLBACK_MS = 350L
    private const val LATE_REPLY_WINDOW_MS = 1_500L

    /** The density the cluster display is declared with: the map's text is drawn at 1:1 with it. */
    const val DENSITY = 160

    /**
     * The extra map's densities (#86), in dpi, lowest first, as the settings offer them. Maps sizes
     * its panels in dp, and one dp takes density / 160 pixels: a lower density draws smaller panels
     * and more map on the same picture, a higher one larger panels. The picture's size does not
     * change. 120 (ldpi) and 160 (mdpi) are Android's standard densities, for which apps ship their
     * own icons; at the others the phone rescales the nearest ones.
     */
    val MAP_DENSITIES = listOf(80, 100, 110, 120, 140, 160, 200, 240)

    /** The cluster starts at 100 dpi, small enough to leave Maps room for its arrival bar. */
    const val DEFAULT_CLUSTER_DENSITY = 100

    /** An app's tile starts at the normal density. */
    const val DEFAULT_TILE_DENSITY = DENSITY

    /** The density declared for [dpi]: itself when listed, the normal one otherwise. */
    fun density(dpi: Int): Int = if (dpi in MAP_DENSITIES) dpi else DENSITY

    /** The listed density nearest to a size kept in percent by 2.2.8-beta16 to beta20 (lower on a tie). */
    fun densityOfPercent(percent: Int): Int =
        MAP_DENSITIES.minByOrNull { kotlin.math.abs(it - DENSITY * percent / 100f) } ?: DENSITY

    /** UiTheme values. */
    const val THEME_AUTOMATIC = 0L
    const val THEME_LIGHT = 1L
    const val THEME_DARK = 2L

    @Volatile private var stats: ClusterProbeStats? = null

    /** The theme the extra map is declared with, from the settings. */
    fun declaredThemeNow(): Long {
        val settings = com.andrerinas.openheadunit.App.instance?.let { com.andrerinas.openheadunit.App.provide(it).settings }
        return mapTheme(settings?.mapTarget, settings?.mapTheme)
    }

    /**
     * Always dark on the cluster. In the tile: light, dark, or automatic. Declared automatic, the
     * phone itself follows the night mode it is sent, at once and without a reconnection (measured
     * 2026-11-29: Android Auto's "Setting theme for display 1 to UI_THEME_AUTOMATIC", then the map
     * switches with each night mode change). A light or dark declaration holds for the session.
     */
    fun mapTheme(target: Int?, theme: Int?): Long = when {
        target == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER -> THEME_DARK
        theme == com.andrerinas.openheadunit.utils.Settings.MAP_THEME_LIGHT -> THEME_LIGHT
        theme == com.andrerinas.openheadunit.utils.Settings.MAP_THEME_DARK -> THEME_DARK
        else -> THEME_AUTOMATIC
    }

    /** The density declared for the running session's extra map. */
    @Volatile var declaredDensity: Int = DENSITY
        private set

    /** The layout declared for the running session, null when no cluster display was declared. */
    @Volatile var declaredLayout: ClusterGeometry.Layout? = null
        private set

    /** The display type declared for the running session (CLUSTER or AUXILIARY). */
    @Volatile var declaredDisplayType: Int = DISPLAY_TYPE_CLUSTER
        private set

    /** True when the running session's extra map is declared as DISPLAY_TYPE_AUXILIARY. */
    val isAuxiliaryActive: Boolean
        get() = declaredLayout != null && declaredDisplayType == DISPLAY_TYPE_AUXILIARY

    /** All video configs advertised in ServiceDiscoveryResponse (index 0 = primary, 1+ = fallback). */
    @Volatile private var declaredConfigs: List<ClusterGeometry.Layout> = emptyList()
    @Volatile private var declaredForTile: Boolean = false
    @Volatile private var declaredTheme: Long = THEME_AUTOMATIC
    @Volatile private var activeTransport: AapTransport? = null
    @Volatile private var channelStarted: Boolean = false

    private class AuxState(var quickDrops: Int = 0, var refused: Boolean = false)
    private class LiveResizeEntry(val gen: Int, val seq: Long, val layout: ClusterGeometry.Layout)

    private const val DEFAULT_PHONE_KEY = "default"
    private val liveResizeLock = Any()
    private val auxStates = mutableMapOf<String, AuxState>()
    private var activePhoneKey: String = DEFAULT_PHONE_KEY
    private var sessionPhoneKey: String = DEFAULT_PHONE_KEY
    private var sessionGeneration = 0
    private var liveResizeSeq = 0L
    private var lastAppliedResizeSeq = 0L
    private val timedOutReplyDeadlines = ArrayDeque<Long>()
    private var lastRequestedLayout: ClusterGeometry.Layout? = null
    private val pendingLiveLayouts = ArrayDeque<LiveResizeEntry>()
    private val liveResizeHandler: android.os.Handler? by lazy {
        runCatching { android.os.Looper.getMainLooper()?.let { android.os.Handler(it) } }.getOrNull()
    }
    private fun elapsedNowMs(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)

    private fun pruneTimedOutRepliesLocked(nowMs: Long) {
        while (timedOutReplyDeadlines.isNotEmpty() && timedOutReplyDeadlines.first() <= nowMs) {
            timedOutReplyDeadlines.removeFirst()
        }
    }

    private val liveResizeFallback = Runnable {
        val applied: ClusterGeometry.Layout? = synchronized(liveResizeLock) {
            if (pendingLiveLayouts.isEmpty()) return@synchronized null
            val nowMs = elapsedNowMs()
            pruneTimedOutRepliesLocked(nowMs)
            val last = pendingLiveLayouts.last()
            repeat(pendingLiveLayouts.size) { timedOutReplyDeadlines.addLast(nowMs + LATE_REPLY_WINDOW_MS) }
            pendingLiveLayouts.clear()
            if (applyLiveLayoutLocked(last.gen, last.seq, last.layout, "timeout fallback")) last.layout else null
        }
        if (applied != null) onLiveResized?.invoke(applied)
    }

    /** Called when a live 0x8009 resize completes on the secondary display. */
    @Volatile var onLiveResized: ((ClusterGeometry.Layout) -> Unit)? = null

    /** Called when channel 14 receives MEDIA_MESSAGE_START and is ready for live 0x8009 updates. */
    @Volatile var onChannelStarted: (() -> Unit)? = null

    /** True when the active session was declared for a launcher tile (not the instrument cluster). */
    val isDeclaredForTile: Boolean get() = declaredForTile && declaredLayout != null

    /** Records the identity of the connecting phone before ServiceDiscoveryResponse runs. */
    fun onPhoneConnected(phoneKey: String?) {
        synchronized(liveResizeLock) {
            activePhoneKey = phoneKey?.takeIf { it.isNotBlank() } ?: DEFAULT_PHONE_KEY
        }
    }

    /** Resets the automatic AUXILIARY fallback latch (e.g. when extra-map settings change). */
    fun resetAuxiliaryFallback() {
        synchronized(liveResizeLock) {
            auxStates.clear()
        }
    }

    /** When this session declared the cluster display (elapsed realtime), null between sessions. */
    @Volatile private var declaredAtMs: Long? = null

    /** How long ago this session declared the cluster display, null when it did not. */
    fun declaredAgoMs(nowMs: Long): Long? = declaredAtMs?.let { nowMs - it }

    /** Told (outside any lock) when a session declares the cluster display. */
    @Volatile var onDeclared: (() -> Unit)? = null

    /** Called when the session that declared it ends (the tile's reason goes with it, MG4Dash #164). */
    @Volatile var onEnded: (() -> Unit)? = null

    /**
     * VideoConfiguration field 11, UiConfig: 1 margins (Insets: 1 top, 2 bottom, 3 left, 4 right),
     * 4 ui_theme.
     */
    internal fun uiConfig(layout: ClusterGeometry.Layout, theme: Long): Media.UiConfig =
        Media.UiConfig.newBuilder()
            .setMargins(
                Media.Insets.newBuilder()
                    .setTop(layout.top)
                    .setBottom(layout.bottom)
                    .setLeft(layout.left)
                    .setRight(layout.right)
                    .build()
            )
            .setUiTheme(theme.toInt())
            .build()

    /**
     * Builds the UiConfig sent in a live 0x8009 UpdateUiConfigRequest on channel 14.
     *
     * Gearhead rejects an explicit ui_theme field on protocol < 4.3 (and merges into the prior
     * UiConfig so the initial theme is kept). On >= 4.3 it replaces the whole UiConfig and rejects
     * any changed ui_theme: omit ui_theme when THEME_AUTOMATIC (0), preserve it when Light/Dark.
     */
    internal fun liveUiConfig(
        layout: ClusterGeometry.Layout,
        theme: Long,
        protocolAtLeast43: Boolean = com.andrerinas.openheadunit.aap.protocol.messages.Messages.askedAtLeast(4, 3),
    ): Media.UiConfig =
        Media.UiConfig.newBuilder().apply {
            margins = Media.Insets.newBuilder()
                .setTop(layout.top)
                .setBottom(layout.bottom)
                .setLeft(layout.left)
                .setRight(layout.right)
                .build()
            if (protocolAtLeast43 && theme != THEME_AUTOMATIC) {
                uiTheme = theme.toInt()
            }
        }.build()

    /** Called while the service discovery response is built; adds the sink when enabled. */
    fun declare(
        services: MutableList<Control.Service>,
        enabled: Boolean,
        nowMs: Long,
        layout: ClusterGeometry.Layout = ClusterGeometry.DEFAULT,
        theme: Long = declaredThemeNow(),
        density: Int = DENSITY,
        forTile: Boolean = false,
        configs: List<ClusterGeometry.Layout> = listOf(layout),
    ) {
        val effectiveConfigs: List<ClusterGeometry.Layout>
        val primary: ClusterGeometry.Layout
        val useAuxiliary: Boolean
        val displayTypeToUse: Int
        val declareGen: Int
        val myStats: ClusterProbeStats
        synchronized(liveResizeLock) {
            declareGen = ++sessionGeneration
            liveResizeSeq = 0L
            lastAppliedResizeSeq = 0L
            timedOutReplyDeadlines.clear()
            pendingLiveLayouts.clear()
            liveResizeHandler?.removeCallbacks(liveResizeFallback)
            stats = null
            declaredAtMs = null
            declaredLayout = null
            declaredConfigs = emptyList()
            declaredForTile = false
            declaredDisplayType = DISPLAY_TYPE_CLUSTER
            activeTransport = null
            channelStarted = false
            lastRequestedLayout = null
            if (!enabled) return
            effectiveConfigs = configs.distinctBy { it.resolution }.ifEmpty { listOf(layout) }
            primary = effectiveConfigs.first()
            sessionPhoneKey = activePhoneKey
            useAuxiliary = forTile && auxStates[sessionPhoneKey]?.refused != true
            displayTypeToUse = if (useAuxiliary) DISPLAY_TYPE_AUXILIARY else DISPLAY_TYPE_CLUSTER
            declaredConfigs = effectiveConfigs
            declaredLayout = primary
            declaredForTile = forTile
            declaredDisplayType = displayTypeToUse
            declaredDensity = density
            declaredTheme = theme
            lastRequestedLayout = primary
            declaredAtMs = nowMs
            myStats = ClusterProbeStats(nowMs)
            stats = myStats
        }
        val sink = Control.Service.MediaSinkService.newBuilder().apply {
            // As aa-proxy-rs declares the cluster displays it adds to real head units: no audio type,
            // not marked for calls, and a full video configuration with its UI config. The first
            // probe (audio type NONE, available in calls, no UI config) made a phone drop the
            // session a second after the service discovery, wired and wireless (#77).
            availableType = Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
            for (cfg in effectiveConfigs) {
                val resolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType.forNumber(cfg.resolution)
                addVideoConfigs(Control.Service.MediaSinkService.VideoConfiguration.newBuilder().apply {
                    codecResolution = resolution
                    frameRate = Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30
                    setDensity(density)
                    // The older margin fields, kept in step with the UI config's margins.
                    setMarginWidth(cfg.marginWidth)
                    setMarginHeight(cfg.marginHeight)
                    setDecoderAdditionalDepth(0)
                    setViewingDistance(300)
                    setPixelAspectRatioE4(10000)
                    setRealDensity(density)
                    setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                    setUiConfig(uiConfig(cfg, theme))
                })
            }
            setDisplayId(DISPLAY_ID)
            setDisplayType(displayTypeToUse)
            if (useAuxiliary) {
                setInitialContentType(KEYCODE_NAVIGATION)
            }
        }.build()
        // The main screen said explicitly: display 0, type MAIN, as a recent head unit does.
        val main = services.indexOfFirst { it.id == MAIN_VIDEO_CHANNEL && it.hasMediaSinkService() }
        if (main >= 0) {
            val video = services[main]
            services[main] = video.toBuilder().setMediaSinkService(
                video.mediaSinkService.toBuilder()
                    .setDisplayId(0)
                    .setDisplayType(0)
            ).build()
        }
        services.add(Control.Service.newBuilder().setId(CHANNEL).setMediaSinkService(sink).build())
        val input = Control.Service.InputSourceService.newBuilder().apply {
            CLUSTER_KEYCODES.forEach { addKeycodesSupported(it) }
            setDisplayId(DISPLAY_ID)
        }.build()
        services.add(Control.Service.newBuilder().setId(INPUT_CHANNEL).setInputSourceService(input).build())
        if (synchronized(liveResizeLock) { sessionGeneration != declareGen || stats !== myStats }) return
        ClusterVideo.declared(primary)
        val supersededEnded = synchronized(liveResizeLock) {
            when {
                sessionGeneration == declareGen && stats === myStats -> null
                stats == null -> true
                else -> false
            }
        }
        if (supersededEnded != null) {
            if (supersededEnded) ClusterVideo.stop()
            return
        }
        ClusterLog.i(
            "declared ${if (useAuxiliary) "AUXILIARY" else "CLUSTER"} " +
                "${effectiveConfigs.joinToString("/") { "${it.codecWidth}x${it.codecHeight}" }}, " +
                "picture ${primary.contentWidth}x${primary.contentHeight} at ${primary.left},${primary.top}, " +
                "$density dpi, theme ${themeName(theme)}"
        )
        onDeclared?.let { hook -> Thread { hook() }.start() }
    }

    /**
     * True when the active secondary display was declared for a launcher tile, has received
     * MEDIA_MESSAGE_START on channel 14, and can resize live via 0x8009 without reconnecting.
     */
    fun canResizeLive(tileWidth: Int, tileHeight: Int): Boolean =
        tileWidth > 0 && tileHeight > 0 && synchronized(liveResizeLock) {
            declaredForTile && channelStarted && activeTransport?.let { !it.isQuit } == true && declaredLayout != null
        }

    /**
     * Resizes the active tile's secondary display inside its negotiated codec frame via a valid
     * 0x8009 UpdateUiConfigRequest, without reconnecting Android Auto. Returns true if handled
     * (already at target size or 0x8009 sent).
     */
    fun resizeTileLive(tileWidth: Int, tileHeight: Int): Boolean {
        if (tileWidth <= 0 || tileHeight <= 0) return false
        val next: ClusterGeometry.Layout
        synchronized(liveResizeLock) {
            val current = declaredLayout ?: return false
            val t = activeTransport
            if (!declaredForTile || !channelStarted || t == null || t.isQuit) return false
            pruneTimedOutRepliesLocked(elapsedNowMs())
            val target = ClusterGeometry.forTileInFrame(tileWidth, tileHeight, current.resolution)
            val baseline = lastRequestedLayout ?: current
            if (target == baseline) {
                return true
            }
            next = target
            lastRequestedLayout = next
            pendingLiveLayouts.addLast(LiveResizeEntry(sessionGeneration, ++liveResizeSeq, next))
            liveResizeHandler?.removeCallbacks(liveResizeFallback)
            liveResizeHandler?.postDelayed(liveResizeFallback, LIVE_UI_REPLY_FALLBACK_MS)
            val req = Media.UpdateUiConfigRequest.newBuilder()
                .setUiConfig(liveUiConfig(next, declaredTheme))
                .build()
            t.send(AapMessage(CHANNEL, Media.MsgType.MEDIA_MESSAGE_UPDATE_UI_CONFIG_REQUEST_VALUE, req))
        }
        ClusterLog.i(
            "live resize 0x8009 -> ${next.contentWidth}x${next.contentHeight} " +
                "(L=${next.left} T=${next.top} R=${next.right} B=${next.bottom} in ${next.codecWidth}x${next.codecHeight})"
        )
        return true
    }

    /** Must be called while holding [liveResizeLock]. */
    private fun applyLiveLayoutLocked(
        expectedGeneration: Int,
        seq: Long,
        next: ClusterGeometry.Layout,
        source: String,
    ): Boolean {
        val current = declaredLayout ?: return false
        if (expectedGeneration != sessionGeneration ||
            seq <= lastAppliedResizeSeq ||
            current.resolution != next.resolution
        ) {
            return false
        }
        lastAppliedResizeSeq = seq
        declaredLayout = next
        ClusterVideo.updateLayout(next)
        ClusterLog.i("live resize applied ($source): ${next.contentWidth}x${next.contentHeight}")
        return true
    }

    private fun themeName(theme: Long) = when (theme) {
        THEME_LIGHT -> "light"
        THEME_DARK -> "dark"
        else -> "automatic"
    }

    /**
     * Takes every message on [CHANNEL] except the channel open, which the gateway answers as for
     * any channel. Returns false when the probe is off or the message is not its own.
     */
    internal fun handle(message: AapMessage, transport: AapTransport, nowMs: Long): Boolean {
        val s = stats ?: return false
        if (!owns(message.channel)) return false
        val flags = message.flags.toInt()
        if (message.channel == INPUT_CHANNEL) {
            if (flags and FLAG_FIRST == 0 || message.type == MSG_CHANNEL_OPEN) return message.type != MSG_CHANNEL_OPEN
            if (message.type == Input.MsgType.BINDINGREQUEST_VALUE) {
                AppLog.i("[ClusterProbe] phone bound the cluster's keys")
                transport.send(AapMessage(INPUT_CHANNEL, Input.MsgType.BINDINGRESPONSE_VALUE,
                    Input.BindingResponse.newBuilder().setStatus(Common.MessageStatus.STATUS_SUCCESS).build()))
            } else {
                AppLog.i("[ClusterProbe] input message type ${message.type}, ${message.size} bytes")
            }
            return true
        }
        // A continuation fragment has no type of its own: it is the rest of a frame.
        if (flags and FLAG_FIRST == 0) {
            s.onBytes(message.size)
            ClusterVideo.process(message)
            return true
        }
        when (message.type) {
            MSG_CHANNEL_OPEN -> {
                s.onOpen(nowMs)
                AppLog.i("[ClusterProbe] phone opened the cluster channel")
                return false
            }
            Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                val request = message.parse(Media.MediaSetupRequest.newBuilder()).build()
                s.onSetup(nowMs)
                AppLog.i("[ClusterProbe] setup request, codec type ${request.type}")
                val cfgBuilder = Media.Config.newBuilder()
                    .setStatus(Media.Config.ConfigStatus.HEADUNIT)
                    .setMaxUnacked(4)
                val count = declaredConfigs.size.coerceAtLeast(1)
                for (i in 0 until count) cfgBuilder.addConfigurationIndices(i)
                transport.send(AapMessage(CHANNEL, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE, cfgBuilder.build()))
                transport.send(AapMessage(CHANNEL, Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE,
                    Media.VideoFocusNotification.newBuilder()
                        .setMode(Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED)
                        .setUnsolicited(true)
                        .build()))
            }
            Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                val start = message.parse(Media.Start.newBuilder()).build()
                transport.setSessionId(CHANNEL, start.sessionId)
                s.onStart(nowMs)
                val prepared = synchronized(liveResizeLock) {
                    if (stats !== s || declaredLayout == null) return@synchronized null
                    val startGen = ++sessionGeneration
                    pruneTimedOutRepliesLocked(nowMs)
                    repeat(pendingLiveLayouts.size) { timedOutReplyDeadlines.addLast(nowMs + LATE_REPLY_WINDOW_MS) }
                    pendingLiveLayouts.clear()
                    liveResizeHandler?.removeCallbacks(liveResizeFallback)
                    channelStarted = false
                    val cfg = declaredConfigs.getOrNull(start.configurationIndex)
                    // Keep any live 0x8009 layout on STOP -> START of the same codec resolution;
                    // only reset to the declared config when the resolution changed.
                    val chosen = if (cfg != null && declaredLayout?.resolution == cfg.resolution) {
                        declaredLayout
                    } else {
                        cfg ?: declaredLayout
                    }
                    if (chosen != null) startGen to chosen else null
                } ?: return true
                val (startGen, chosen) = prepared
                ClusterVideo.onConfigurationSelected(chosen)
                val published = synchronized(liveResizeLock) {
                    if (stats !== s || sessionGeneration != startGen || declaredLayout == null) {
                        return@synchronized false
                    }
                    liveResizeSeq = 0L
                    lastAppliedResizeSeq = 0L
                    activeTransport = transport
                    channelStarted = true
                    declaredLayout = chosen
                    lastRequestedLayout = chosen
                    true
                }
                if (!published) return true
                AppLog.i("[ClusterProbe] start, session ${start.sessionId}, config ${start.configurationIndex} (${chosen.codecWidth}x${chosen.codecHeight})")
                onChannelStarted?.invoke()
            }
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> {
                s.onStop()
                synchronized(liveResizeLock) {
                    channelStarted = false
                    pruneTimedOutRepliesLocked(nowMs)
                    repeat(pendingLiveLayouts.size) { timedOutReplyDeadlines.addLast(nowMs + LATE_REPLY_WINDOW_MS) }
                    pendingLiveLayouts.clear()
                    liveResizeHandler?.removeCallbacks(liveResizeFallback)
                }
                AppLog.i("[ClusterProbe] stop")
            }
            Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE, Media.MsgType.MEDIA_MESSAGE_DATA_VALUE -> {
                val first = s.onFrame(message.type == Media.MsgType.MEDIA_MESSAGE_CODEC_CONFIG_VALUE, message.size, nowMs)
                if (first) AppLog.i("[ClusterProbe] first ${if (message.type == 1) "codec config" else "frame"} from the phone")
                ClusterVideo.process(message)
                transport.sendMediaAck(CHANNEL)
            }
            Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE -> {
                val focus = message.parse(Media.VideoFocusRequestNotification.newBuilder()).build()
                AppLog.i("[ClusterProbe] focus request ${focus.mode} (${focus.reason})")
            }
            Media.MsgType.MEDIA_MESSAGE_UPDATE_UI_CONFIG_REPLY_VALUE -> {
                var applied: ClusterGeometry.Layout? = null
                var droppedTimedOut = false
                var hadPending = false
                synchronized(liveResizeLock) {
                    pruneTimedOutRepliesLocked(nowMs)
                    if (timedOutReplyDeadlines.isNotEmpty()) {
                        timedOutReplyDeadlines.removeFirst()
                        droppedTimedOut = true
                    } else {
                        val pending = pendingLiveLayouts.removeFirstOrNull()
                        if (pending != null) {
                            hadPending = true
                            if (pendingLiveLayouts.isEmpty()) {
                                liveResizeHandler?.removeCallbacks(liveResizeFallback)
                            }
                            if (applyLiveLayoutLocked(pending.gen, pending.seq, pending.layout, "0x800A reply")) {
                                applied = pending.layout
                            }
                        }
                    }
                }
                val appliedLayout = applied
                if (appliedLayout != null) {
                    onLiveResized?.invoke(appliedLayout)
                } else if (droppedTimedOut) {
                    ClusterLog.i("RX 0x800A UpdateUiConfigReply (late reply after timeout, ignored)")
                } else if (!hadPending) {
                    ClusterLog.i("RX 0x800A UpdateUiConfigReply (${message.size} bytes)")
                }
            }
            else -> AppLog.i("[ClusterProbe] message type ${message.type}, ${message.size} bytes")
        }
        return true
    }

    /** Logs what the phone did with the sink; called once when the session ends. */
    fun logSummary(nowMs: Long) {
        val s: ClusterProbeStats?
        val phoneKey: String
        val wasAuxiliary: Boolean
        synchronized(liveResizeLock) {
            s = stats
            stats = null
            sessionGeneration++
            liveResizeSeq = 0L
            lastAppliedResizeSeq = 0L
            timedOutReplyDeadlines.clear()
            pendingLiveLayouts.clear()
            liveResizeHandler?.removeCallbacks(liveResizeFallback)
            activeTransport = null
            channelStarted = false
            lastRequestedLayout = null
            declaredLayout = null
            declaredConfigs = emptyList()
            declaredForTile = false
            phoneKey = sessionPhoneKey
            wasAuxiliary = declaredDisplayType == DISPLAY_TYPE_AUXILIARY
            declaredDisplayType = DISPLAY_TYPE_CLUSTER
            declaredAtMs = null
        }
        ClusterVideo.stop()
        onEnded?.invoke()
        if (s == null) return
        val sessionMs = nowMs - s.declaredAt
        AppLog.i("[ClusterProbe] ${s.summary(nowMs)}")
        if (wasAuxiliary) {
            synchronized(liveResizeLock) {
                val aux = auxStates.getOrPut(phoneKey) { AuxState() }
                if (s.furthest == "streamed") {
                    aux.quickDrops = 0
                    aux.refused = false
                } else if (sessionMs >= ProjectionTilePolicy.MAP_WAIT_MS || ++aux.quickDrops >= ClusterRefusals.LIMIT) {
                    aux.refused = true
                    ClusterLog.i("phone did not stream AUXILIARY display (${s.furthest}, ${sessionMs}ms) — falling back to CLUSTER on next connection")
                }
            }
        }
        // A phone that drops the session as soon as the cluster display is declared would make
        // Android Auto unusable: after two such sessions in a row, it is no longer declared.
        val app = com.andrerinas.openheadunit.App.instance ?: return
        val settings = com.andrerinas.openheadunit.App.provide(app).settings
        val refused = ClusterRefusals.next(settings.clusterRefusals, s.furthest, nowMs - s.declaredAt)
        if (refused != settings.clusterRefusals) settings.clusterRefusals = refused
        if (ClusterRefusals.stopsDeclaring(refused, settings.mapTarget)) {
            AppLog.w("[ClusterProbe] the phone refused the cluster display twice: no longer declared")
        }
    }

    private const val FLAG_FIRST = 0x01
    private const val MSG_CHANNEL_OPEN = Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE
}

/** What the phone did with the cluster sink during one session. Times are elapsed-realtime ms. */
class ClusterProbeStats(private val declaredAtMs: Long) {
    val declaredAt: Long get() = declaredAtMs
    private var openAtMs = -1L
    private var setupAtMs = -1L
    private var startAtMs = -1L
    private var firstFrameAtMs = -1L
    private var lastFrameAtMs = -1L
    private var stops = 0
    private var codecConfigs = 0
    private var frames = 0
    private var bytes = 0L

    fun onOpen(nowMs: Long) { if (openAtMs < 0) openAtMs = nowMs }
    fun onSetup(nowMs: Long) { if (setupAtMs < 0) setupAtMs = nowMs }
    fun onStart(nowMs: Long) { if (startAtMs < 0) startAtMs = nowMs }
    fun onStop() { stops++ }
    fun onBytes(size: Int) { bytes += size }

    /** Returns true for the first message carrying video (config or frame). */
    fun onFrame(codecConfig: Boolean, size: Int, nowMs: Long): Boolean {
        val first = codecConfigs + frames == 0
        if (codecConfig) codecConfigs++ else frames++
        bytes += size
        if (first) firstFrameAtMs = nowMs
        lastFrameAtMs = nowMs
        return first
    }

    /** How far the phone went: the first step it never reached ends the probe. */
    val furthest: String
        get() = when {
            frames > 0 -> "streamed"
            codecConfigs > 0 -> "codec config only"
            startAtMs >= 0 -> "started, no video"
            setupAtMs >= 0 -> "set up, never started"
            openAtMs >= 0 -> "opened, never set up"
            else -> "declared, never opened"
        }

    fun summary(nowMs: Long): String {
        fun at(t: Long) = if (t < 0) "-" else "+${t - declaredAtMs} ms"
        val streamMs = lastFrameAtMs - firstFrameAtMs
        val fps = if (frames > 1 && streamMs > 0) "%.1f".format(java.util.Locale.ROOT, (frames - 1) * 1000.0 / streamMs) else "-"
        val kbps = if (streamMs > 0) "%.0f".format(java.util.Locale.ROOT, bytes * 8.0 / streamMs) else "-"
        return "result=$furthest open=${at(openAtMs)} setup=${at(setupAtMs)} start=${at(startAtMs)} " +
            "firstVideo=${at(firstFrameAtMs)} codecConfigs=$codecConfigs frames=$frames bytes=$bytes " +
            "fps=$fps kbps=$kbps stops=$stops session=${nowMs - declaredAtMs} ms"
    }
}

/** Sessions in a row the phone dropped right after the cluster display was declared (#77). */
object ClusterRefusals {
    const val LIMIT = 2
    /** A session shorter than this that never opened the cluster channel counts as a refusal. */
    const val QUICK_MS = 5_000L

    /**
     * Whether the cluster display stops being declared after [refusals]: on the cluster only. For
     * another app's tile it always is (MG4Dash #164): without it the tile got Android Auto's main
     * picture, cropped, which looks broken rather than missing.
     */
    fun stopsDeclaring(refusals: Int, mapTarget: Int): Boolean =
        mapTarget == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER && refusals >= LIMIT

    fun next(previous: Int, furthest: String, sessionMs: Long): Int = when {
        furthest == "declared, never opened" && sessionMs < QUICK_MS -> previous + 1
        furthest == "declared, never opened" -> previous
        else -> 0
    }
}

/**
 * The cluster map's few key facts (what was declared, what the decoder got, what the tile shows),
 * in logcat as well as the app's log: the app's log is off by default, and these lines are what
 * tells a wrong size from a wrong picture. No position, no personal data.
 */
object ClusterLog {
    const val TAG = "MG4LinkCluster"

    fun i(message: String) {
        android.util.Log.i(TAG, message)
        AppLog.i("[Cluster] $message")
    }
}
