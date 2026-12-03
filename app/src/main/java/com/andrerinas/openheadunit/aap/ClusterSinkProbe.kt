package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Common
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.utils.AppLog
import com.google.protobuf.UnknownFieldSet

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

    // MediaSinkService fields this pre-generated Control.java lacks, sent as unknown fields:
    // 6 display_id, 7 display_type (0 main, 1 cluster, 2 auxiliary).
    private const val FIELD_DISPLAY_ID = 6
    private const val FIELD_DISPLAY_TYPE = 7
    private const val DISPLAY_ID = 1L
    private const val DISPLAY_TYPE_CLUSTER = 1L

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

    /** When this session declared the cluster display (elapsed realtime), null between sessions. */
    @Volatile private var declaredAtMs: Long? = null

    /** How long ago this session declared the cluster display, null when it did not. */
    fun declaredAgoMs(nowMs: Long): Long? = declaredAtMs?.let { nowMs - it }

    /** Told (outside any lock) when a session declares the cluster display. */
    @Volatile var onDeclared: (() -> Unit)? = null

    /** Called when the session that declared it ends (the tile's reason goes with it, MG4Dash #164). */
    @Volatile var onEnded: (() -> Unit)? = null

    // VideoConfiguration fields this pre-generated Control.java lacks: 7 viewing_distance (mm),
    // 9 real_density, 11 ui_config.
    private fun videoExtras(layout: ClusterGeometry.Layout, theme: Long, density: Int): UnknownFieldSet {
        fun varint(v: Long) = UnknownFieldSet.Field.newBuilder().addVarint(v).build()
        return UnknownFieldSet.newBuilder()
            .addField(7, varint(300))
            .addField(9, varint(density.toLong()))
            .addField(11, UnknownFieldSet.Field.newBuilder().addLengthDelimited(uiConfig(layout, theme).toByteString()).build())
            .build()
    }

    /**
     * VideoConfiguration field 11, UiConfig: 1 margins (Insets: 1 top, 2 bottom, 3 left, 4 right),
     * 4 ui_theme.
     *
     * The margins here are what gives the picture its size: the phone draws in the frame less these
     * margins, at (left, top). Without them it ignores the older margin fields (3 and 4) and draws
     * the whole frame, and a tile then shows the middle of a wider map with its sides cut. That is
     * what happened when they were taken out of this message on 2026-11-29; measured since on the
     * phone for every tile size.
     */
    internal fun uiConfig(layout: ClusterGeometry.Layout, theme: Long): UnknownFieldSet {
        fun varint(v: Long) = UnknownFieldSet.Field.newBuilder().addVarint(v).build()
        val margins = UnknownFieldSet.newBuilder()
            .addField(1, varint(layout.top.toLong()))
            .addField(2, varint(layout.bottom.toLong()))
            .addField(3, varint(layout.left.toLong()))
            .addField(4, varint(layout.right.toLong()))
            .build()
        return UnknownFieldSet.newBuilder()
            .addField(1, UnknownFieldSet.Field.newBuilder().addLengthDelimited(margins.toByteString()).build())
            .addField(4, varint(theme))
            .build()
    }

    /** Called while the service discovery response is built; adds the sink when enabled. */
    fun declare(
        services: MutableList<Control.Service>,
        enabled: Boolean,
        nowMs: Long,
        layout: ClusterGeometry.Layout = ClusterGeometry.DEFAULT,
        theme: Long = declaredThemeNow(),
        density: Int = DENSITY,
    ) {
        stats = null
        declaredLayout = null
        declaredAtMs = null
        if (!enabled) return
        declaredLayout = layout
        declaredDensity = density
        declaredAtMs = nowMs
        val resolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType.forNumber(layout.resolution)
        val sink = Control.Service.MediaSinkService.newBuilder().apply {
            // As aa-proxy-rs declares the cluster displays it adds to real head units: no audio type,
            // not marked for calls, and a full video configuration with its UI config. The first
            // probe (audio type NONE, available in calls, no UI config) made a phone drop the
            // session a second after the service discovery, wired and wireless (#77).
            availableType = Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
            addVideoConfigs(Control.Service.MediaSinkService.VideoConfiguration.newBuilder().apply {
                codecResolution = resolution
                frameRate = Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30
                setDensity(density)
                // The older margin fields, kept in step with the UI config's margins.
                setMarginWidth(layout.marginWidth)
                setMarginHeight(layout.marginHeight)
                setDecoderAdditionalDepth(0)
                setPixelAspectRatioE4(10000)
                setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                mergeUnknownFields(videoExtras(layout, theme, density))
            })
            mergeUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(FIELD_DISPLAY_ID, UnknownFieldSet.Field.newBuilder().addVarint(DISPLAY_ID).build())
                    .addField(FIELD_DISPLAY_TYPE, UnknownFieldSet.Field.newBuilder().addVarint(DISPLAY_TYPE_CLUSTER).build())
                    .build(),
            )
        }.build()
        // The main screen said explicitly: display 0, type MAIN, as a recent head unit does.
        val main = services.indexOfFirst { it.id == MAIN_VIDEO_CHANNEL && it.hasMediaSinkService() }
        if (main >= 0) {
            val video = services[main]
            services[main] = video.toBuilder().setMediaSinkService(video.mediaSinkService.toBuilder().mergeUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(FIELD_DISPLAY_ID, UnknownFieldSet.Field.newBuilder().addVarint(0).build())
                    .addField(FIELD_DISPLAY_TYPE, UnknownFieldSet.Field.newBuilder().addVarint(0).build())
                    .build(),
            )).build()
        }
        services.add(Control.Service.newBuilder().setId(CHANNEL).setMediaSinkService(sink).build())
        val input = Control.Service.InputSourceService.newBuilder().apply {
            CLUSTER_KEYCODES.forEach { addKeycodesSupported(it) }
            mergeUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(FIELD_INPUT_DISPLAY_ID, UnknownFieldSet.Field.newBuilder().addVarint(DISPLAY_ID).build())
                    .build(),
            )
        }.build()
        services.add(Control.Service.newBuilder().setId(INPUT_CHANNEL).setInputSourceService(input).build())
        stats = ClusterProbeStats(nowMs)
        ClusterVideo.declared(layout)
        ClusterLog.i("declared ${layout.codecWidth}x${layout.codecHeight}, picture ${layout.contentWidth}x${layout.contentHeight} " +
            "at ${layout.left},${layout.top}, $density dpi, theme ${themeName(theme)}")
        onDeclared?.let { hook -> Thread { hook() }.start() }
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
                transport.send(AapMessage(CHANNEL, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE,
                    Media.Config.newBuilder()
                        .setStatus(Media.Config.ConfigStatus.HEADUNIT)
                        .setMaxUnacked(4)
                        .addConfigurationIndices(0)
                        .build()))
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
                AppLog.i("[ClusterProbe] start, session ${start.sessionId}, config ${start.configurationIndex}")
            }
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> {
                s.onStop()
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
            else -> AppLog.i("[ClusterProbe] message type ${message.type}, ${message.size} bytes")
        }
        return true
    }

    /** Logs what the phone did with the sink; called once when the session ends. */
    fun logSummary(nowMs: Long) {
        ClusterVideo.stop()
        declaredAtMs = null
        onEnded?.invoke()
        val s = stats ?: return
        stats = null
        AppLog.i("[ClusterProbe] ${s.summary(nowMs)}")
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
