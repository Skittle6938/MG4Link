package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Common
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.utils.AppLog
import com.google.protobuf.UnknownFieldSet

/**
 * The instrument cluster display Android Auto draws a reduced map for (#77), declared for the
 * tile another app lends ([ProjectionTileService], [ClusterVideo]) or, in test mode, as a probe.
 *
 * Declares a small H.264 sink marked as a cluster display and records what the phone does with
 * it: whether it opens the channel, sets the sink up, starts it, sends a codec configuration and
 * frames, and at which rate. Nothing is decoded or drawn: the frames are counted, acknowledged so
 * the phone keeps sending, and dropped. The answer is the `[ClusterProbe]` summary in the log at
 * the end of the session; "declared, never opened" means the phone does not offer a cluster
 * stream to this head unit and #77 stops there.
 *
 * Off unless test mode and the probe setting are both on, so a normal session declares exactly
 * what it declared before.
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

    @Volatile private var stats: ClusterProbeStats? = null
    /**
     * The last night mode sent to the phone: the cluster display is declared light or dark with
     * it, as Android Auto draws cluster maps dark otherwise (UI_THEME 1 light, 2 dark, 0 automatic).
     */
    @Volatile var night: Boolean? = null
    @Volatile private var transport: AapTransport? = null

    /** UiTheme: 1 light, 2 dark. Always dark on the cluster; in the tile, as the main screen. */
    fun themeFor(isNight: Boolean?): Long {
        val settings = com.andrerinas.openheadunit.App.instance?.let { com.andrerinas.openheadunit.App.provide(it).settings }
        return mapTheme(settings?.mapTarget, settings?.mapTheme, isNight)
    }

    /** Always dark on the cluster; in the tile, light, dark, or as night mode says. */
    fun mapTheme(target: Int?, theme: Int?, isNight: Boolean?): Long = when {
        target == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER -> 2L
        theme == com.andrerinas.openheadunit.utils.Settings.MAP_THEME_LIGHT -> 1L
        theme == com.andrerinas.openheadunit.utils.Settings.MAP_THEME_DARK -> 2L
        isNight == true -> 2L
        else -> 1L
    }

    /** The theme the cluster display was declared with this session, null when not declared. */
    @Volatile var declaredTheme: Long? = null
        private set

    private val reconnectHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val reconnectForTheme = Runnable {
        val app = com.andrerinas.openheadunit.App.instance ?: return@Runnable
        val declared = declaredTheme ?: return@Runnable
        if (themeFor(night) != declared) {
            ProjectionReconnect.reconnect(app, "the map's ${if (night == true) "night" else "day"} theme")
        }
    }

    /** A settling day/night switch must hold this long before the map reconnects for it. */
    private const val THEME_SETTLE_MS = 10_000L

    /**
     * Night mode changed: the map follows at once, with the runtime UI config update the phone
     * takes on a display's channel (MEDIA_MESSAGE_UPDATE_UI_CONFIG, AdditionalVideoConfig.ui_theme),
     * no reconnection.
     */
    fun onNight(isNight: Boolean) {
        night = isNight
        pushTheme()
        // Maps takes the theme only when the display is declared, at the connection: with the
        // automatic theme in the tile, a day/night switch that holds reconnects (#77).
        reconnectHandler.removeCallbacks(reconnectForTheme)
        val declared = declaredTheme ?: return
        if (themeFor(isNight) != declared) reconnectHandler.postDelayed(reconnectForTheme, THEME_SETTLE_MS)
    }

    private fun pushTheme() {
        val t = transport ?: return
        if (stats == null) return
        val theme = themeFor(night)
        val config = UnknownFieldSet.newBuilder()
            .addField(4, UnknownFieldSet.Field.newBuilder().addVarint(theme).build()).build()
        val request = UnknownFieldSet.newBuilder()
            .addField(1, UnknownFieldSet.Field.newBuilder().addLengthDelimited(config.toByteString()).build()).build()
        runCatching {
            t.send(AapMessage(CHANNEL, MSG_UPDATE_UI_CONFIG,
                com.google.protobuf.Empty.newBuilder().setUnknownFields(request).build()))
        }.onFailure { AppLog.w("[ClusterProbe] could not send the theme: ${it.message}") }
        AppLog.i("[ClusterProbe] theme ${if (theme == 1L) "light" else "dark"} sent to the cluster display")
    }
    /** The layout declared for the running session, null when no cluster display was declared. */
    @Volatile var declaredLayout: ClusterGeometry.Layout? = null
        private set

    // VideoConfiguration fields this pre-generated Control.java lacks: 7 viewing_distance (mm),
    // 9 real_density, 11 ui_config (AdditionalVideoConfig, see [additionalConfig]).
    private fun videoExtras(layout: ClusterGeometry.Layout, mode: Int): UnknownFieldSet {
        fun varint(v: Long) = UnknownFieldSet.Field.newBuilder().addVarint(v).build()
        return UnknownFieldSet.newBuilder()
            .addField(7, varint(300))
            .addField(9, varint(160))
            .addField(11, UnknownFieldSet.Field.newBuilder().addLengthDelimited(additionalConfig(layout, mode).toByteString()).build())
            .build()
    }

    /**
     * VideoConfiguration field 11, also the body of a runtime UI config update. The theme always
     * (4 ui_theme); the rest only in the experiments of [ClusterExperiment], which look for the way
     * the phone draws the cluster display at the tile's size:
     * - AdditionalVideoConfig (open-android-auto's trace): 1 min, 2 max, 3 preferred resolution
     *   (VideoResolutionRange 1 width, 2 height, 3 density, 4 fps), 7 margin_configs
     *   (VideoMarginConfig 1 insets: VideoInsets 1 left, 2 top, 3 right, 4 bottom);
     * - the older UiConfig reading (aa-proxy-rs's declaration): 1 margins, 2 content_insets,
     *   3 stable_content_insets, as Insets 1 top, 2 bottom, 3 left, 4 right.
     */
    internal fun additionalConfig(layout: ClusterGeometry.Layout, mode: Int, theme: Long = themeFor(night)): UnknownFieldSet {
        fun varint(v: Long) = UnknownFieldSet.Field.newBuilder().addVarint(v).build()
        fun message(set: UnknownFieldSet) = UnknownFieldSet.Field.newBuilder().addLengthDelimited(set.toByteString()).build()
        fun fields(vararg values: Long) = UnknownFieldSet.newBuilder().apply {
            values.forEachIndexed { i, v -> addField(i + 1, varint(v)) }
        }.build()
        val left = (layout.marginWidth / 2).toLong()
        val right = (layout.marginWidth - layout.marginWidth / 2).toLong()
        val top = (layout.marginHeight / 2).toLong()
        val bottom = (layout.marginHeight - layout.marginHeight / 2).toLong()
        val range = fields(layout.contentWidth.toLong(), layout.contentHeight.toLong(), 160, 30)
        val config = UnknownFieldSet.newBuilder()
        if (mode and ClusterExperiment.LEGACY_MARGINS != 0) config.addField(1, message(fields(top, bottom, left, right)))
        if (mode and ClusterExperiment.LEGACY_CONTENT != 0) {
            config.addField(2, message(fields(top, bottom, left, right)))
            config.addField(3, message(fields(top, bottom, left, right)))
        }
        if (mode and ClusterExperiment.MIN_MAX != 0) {
            config.addField(1, message(range))
            config.addField(2, message(range))
        }
        if (mode and ClusterExperiment.PREFERRED != 0) config.addField(3, message(range))
        config.addField(4, varint(theme))
        if (mode and ClusterExperiment.MARGIN_CONFIGS != 0) {
            val insets = fields(left, top, right, bottom)
            config.addField(7, message(UnknownFieldSet.newBuilder().addField(1, message(insets)).build()))
        }
        return config.build()
    }

    /**
     * Test (#77): the declared layout's [additionalConfig] sent now on the cluster channel as a
     * runtime UI config update, to see whether the phone resizes without a reconnection.
     */
    fun pushLive(): Boolean {
        val t = transport ?: return false
        val layout = declaredLayout ?: return false
        val mode = ClusterExperiment.current() or ClusterExperiment.MARGIN_CONFIGS
        val config = additionalConfig(layout, mode)
        val request = UnknownFieldSet.newBuilder()
            .addField(1, UnknownFieldSet.Field.newBuilder().addLengthDelimited(config.toByteString()).build()).build()
        return runCatching {
            t.send(AapMessage(CHANNEL, MSG_UPDATE_UI_CONFIG, com.google.protobuf.Empty.newBuilder().setUnknownFields(request).build()))
            ClusterExperiment.log("live UI config sent: mode=$mode ${ClusterExperiment.hex(config.toByteArray())}")
            true
        }.getOrDefault(false)
    }

    /** Called while the service discovery response is built; adds the sink when enabled. */
    fun declare(
        services: MutableList<Control.Service>,
        enabled: Boolean,
        nowMs: Long,
        layout: ClusterGeometry.Layout = ClusterGeometry.DEFAULT,
    ) {
        stats = null
        declaredLayout = null
        declaredTheme = null
        if (!enabled) return
        declaredLayout = layout
        declaredTheme = themeFor(night)
        val resolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType.forNumber(layout.resolution)
        val mode = ClusterExperiment.current()
        val aspect = ClusterExperiment.pixelAspect()
        val noMargins = mode and ClusterExperiment.NO_VC_MARGINS != 0
        val sink = Control.Service.MediaSinkService.newBuilder().apply {
            // As aa-proxy-rs declares the cluster displays it adds to real head units: no audio type,
            // not marked for calls, and a full video configuration with its UI config. The first
            // probe (audio type NONE, available in calls, no UI config) made a phone drop the
            // session a second after the service discovery, wired and wireless (#77).
            availableType = Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
            addVideoConfigs(Control.Service.MediaSinkService.VideoConfiguration.newBuilder().apply {
                codecResolution = resolution
                frameRate = Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30
                setDensity(160)
                setMarginWidth(if (noMargins) 0 else layout.marginWidth)
                setMarginHeight(if (noMargins) 0 else layout.marginHeight)
                setDecoderAdditionalDepth(0)
                setPixelAspectRatioE4(aspect)
                setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                mergeUnknownFields(videoExtras(layout, mode))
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
        ClusterVideo.declared(layout.codecWidth, layout.codecHeight)
        AppLog.i("[ClusterProbe] declared cluster sink on channel $CHANNEL (${layout.codecWidth}x${layout.codecHeight}, " +
            "picture ${layout.contentWidth}x${layout.contentHeight}, H.264 30 fps, display_type=cluster)")
        ClusterExperiment.log("declared codec=${layout.codecWidth}x${layout.codecHeight} " +
            "margins=${if (noMargins) 0 else layout.marginWidth}x${if (noMargins) 0 else layout.marginHeight} " +
            "content=${layout.contentWidth}x${layout.contentHeight} mode=$mode aspectE4=$aspect " +
            "field11=${ClusterExperiment.hex(additionalConfig(layout, mode).toByteArray())}")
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
                this.transport = transport
                pushTheme()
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
            MSG_UPDATE_UI_CONFIG_REPLY_FROM_PHONE, MSG_UPDATE_UI_CONFIG -> {
                AppLog.i("[ClusterProbe] UI config message ${message.type} from the phone, ${message.size} bytes")
                ClusterExperiment.log("phone UI config message ${message.type}: ${ClusterExperiment.hex(message.data.copyOf(message.size))}")
            }
            else -> {
                AppLog.i("[ClusterProbe] message type ${message.type}, ${message.size} bytes")
                ClusterExperiment.log("phone message ${message.type}: ${ClusterExperiment.hex(message.data.copyOf(message.size.coerceAtMost(64)))}")
            }
        }
        return true
    }

    /** Logs what the phone did with the sink; called once when the session ends. */
    fun logSummary(nowMs: Long) {
        ClusterVideo.stop()
        transport = null
        val s = stats ?: return
        stats = null
        AppLog.i("[ClusterProbe] ${s.summary(nowMs)}")
        // A phone that drops the session as soon as the cluster display is declared would make
        // Android Auto unusable: after two such sessions in a row, it is no longer declared.
        val app = com.andrerinas.openheadunit.App.instance ?: return
        val settings = com.andrerinas.openheadunit.App.provide(app).settings
        val refused = ClusterRefusals.next(settings.clusterRefusals, s.furthest, nowMs - s.declaredAt)
        if (refused != settings.clusterRefusals) settings.clusterRefusals = refused
        if (refused >= ClusterRefusals.LIMIT) AppLog.w("[ClusterProbe] the phone refused the cluster display twice: no longer declared")
    }

    /** UpdateUiConfigRequest: 0x8009 phone to head unit, 0x800A head unit to phone. */
    private const val MSG_UPDATE_UI_CONFIG = 0x800A
    private const val MSG_UPDATE_UI_CONFIG_REPLY_FROM_PHONE = 0x8009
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

    fun next(previous: Int, furthest: String, sessionMs: Long): Int = when {
        furthest == "declared, never opened" && sessionMs < QUICK_MS -> previous + 1
        furthest == "declared, never opened" -> previous
        else -> 0
    }
}

/**
 * Test only (#77), set from adb: the ways of telling the phone the cluster display's size, to find
 * the one it draws the tile's exact size with. Logged under [TAG] in logcat, read back on the phone
 * (its virtual display's size) and in a grabbed frame ([ClusterVideo.grab]).
 */
object ClusterExperiment {
    const val TAG = "MG4LinkCluster"
    /** The tile's exact size as content, the rest of the codec frame as margins. */
    const val EXACT = 1
    /** AdditionalVideoConfig.margin_configs (field 7). */
    const val MARGIN_CONFIGS = 2
    /** AdditionalVideoConfig.preferred_resolution (field 3) at the content's size. */
    const val PREFERRED = 4
    /** AdditionalVideoConfig.min_resolution and max_resolution (fields 1 and 2) at the content's size. */
    const val MIN_MAX = 8
    /** VideoConfiguration margins (fields 3 and 4) left at 0. */
    const val NO_VC_MARGINS = 16
    /** The older UiConfig reading: margins as Insets in field 1. */
    const val LEGACY_MARGINS = 32
    /** The older UiConfig reading: content and stable content insets in fields 2 and 3. */
    const val LEGACY_CONTENT = 64

    private fun settings() = com.andrerinas.openheadunit.App.instance?.let { com.andrerinas.openheadunit.App.provide(it).settings }
    fun current(): Int = settings()?.clusterExperiment ?: 0
    fun pixelAspect(): Int = settings()?.clusterPixelAspect?.takeIf { it > 0 } ?: 10000

    fun log(message: String) {
        android.util.Log.i(TAG, message)
        AppLog.i("[ClusterExperiment] $message")
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
