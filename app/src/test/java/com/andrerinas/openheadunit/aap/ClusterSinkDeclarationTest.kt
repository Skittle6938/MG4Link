package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.WireFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * #77: the cluster sink as the phone reads it, against the protocol's MediaSinkService and
 * VideoConfiguration field numbers, declared as aa-proxy-rs declares the cluster displays it adds.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ClusterSinkDeclarationTest {

    private fun declared(
        layout: ClusterGeometry.Layout = ClusterGeometry.DEFAULT,
        theme: Long = ClusterSinkProbe.THEME_AUTOMATIC,
        density: Int = ClusterSinkProbe.DENSITY,
    ): WireFields {
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 0, layout = layout, theme = theme, density = density)
        val service = WireFields.parseFrom(services.first { it.id == ClusterSinkProbe.CHANNEL }.toByteArray())
        assertEquals(ClusterSinkProbe.CHANNEL.toLong(), service.getField(1).varintList.single())
        return WireFields.parseFrom(service.getField(3).lengthDelimitedList.single())
    }

    @Test fun `a cluster video sink with display id 1, no audio type and not marked for calls`() {
        val sink = declared()
        assertEquals(1L, sink.getField(7).varintList.single()) // display_type CLUSTER
        assertEquals(1L, sink.getField(6).varintList.single()) // display_id
        assertFalse(sink.hasField(2)) // audio_type
        assertFalse(sink.hasField(5)) // available_while_in_call
    }

    @Test fun `the video configuration carries 1280x720, 30 fps, densities, viewing distance and a UI config`() {
        val config = WireFields.parseFrom(declared().getField(4).lengthDelimitedList.single())
        assertEquals(2L, config.getField(1).varintList.single()) // 1280x720, aa-proxy-rs default
        assertEquals(2L, config.getField(2).varintList.single()) // 30 fps
        assertEquals(160L, config.getField(5).varintList.single()) // density
        assertEquals(0L, config.getField(6).varintList.single()) // decoder_additional_depth
        assertEquals(300L, config.getField(7).varintList.single()) // viewing_distance
        assertEquals(10000L, config.getField(8).varintList.single()) // pixel_aspect_ratio_e4
        assertEquals(160L, config.getField(9).varintList.single()) // real_density
        assertTrue(config.hasField(11)) // ui_config
    }

    private fun videoConfig(layout: ClusterGeometry.Layout, theme: Long = ClusterSinkProbe.THEME_AUTOMATIC) =
        WireFields.parseFrom(declared(layout, theme).getField(4).lengthDelimitedList.single())

    private fun uiConfig(config: WireFields) = WireFields.parseFrom(config.getField(11).lengthDelimitedList.single())

    /** UiConfig.margins, an Insets message: 1 top, 2 bottom, 3 left, 4 right. */
    private fun margins(config: WireFields): List<Long> {
        val insets = WireFields.parseFrom(uiConfig(config).getField(1).lengthDelimitedList.single())
        return (1..4).map { insets.getField(it).varintList.single() }
    }

    /**
     * The regression of 2026-11-29: the margins left this message, the phone ignored the older
     * margin fields and drew the whole 1280x720 frame, and the tile showed the middle of a wider
     * map with its sides cut.
     */
    @Test fun `the tile's size is told in the UI config's margins, top, bottom, left, right`() {
        val config = videoConfig(ClusterGeometry.forTile(587, 696))
        assertEquals(2L, config.getField(1).varintList.single()) // 1280x720
        assertEquals(listOf(12L, 12L, 346L, 347L), margins(config))
        // The older fields say the same totals.
        assertEquals(693L, config.getField(3).varintList.single())
        assertEquals(24L, config.getField(4).varintList.single())
    }

    @Test fun `for every tile of MG4 Dash the margins leave exactly its size in the frame`() {
        val frames = mapOf(1L to (800 to 480), 2L to (1280 to 720), 3L to (1920 to 1080))
        val tiles = listOf(595 to 411, 595 to 274, 595 to 696, 1202 to 696, 1202 to 411, 879 to 336, 879 to 688,
            1773 to 336, 587 to 411, 587 to 696, 659 to 252, 1189 to 410, 260 to 260)
        for ((w, h) in tiles) {
            val config = videoConfig(ClusterGeometry.forTile(w, h))
            val (frameWidth, frameHeight) = frames.getValue(config.getField(1).varintList.single())
            val (top, bottom, left, right) = margins(config)
            assertEquals("$w x $h", w.toLong(), frameWidth - left - right)
            assertEquals("$w x $h", h.toLong(), frameHeight - top - bottom)
            // The picture is centred, the odd pixel to the right or the bottom.
            assertTrue("$w x $h", right - left in 0L..1L && bottom - top in 0L..1L)
        }
    }

    @Test fun `without a tile size the whole frame, margins of zero`() {
        assertEquals(listOf(0L, 0L, 0L, 0L), margins(videoConfig(ClusterGeometry.DEFAULT)))
    }

    @Test fun `the theme is declared in the UI config, automatic, light or dark`() {
        for (theme in listOf(ClusterSinkProbe.THEME_AUTOMATIC, ClusterSinkProbe.THEME_LIGHT, ClusterSinkProbe.THEME_DARK)) {
            val ui = uiConfig(videoConfig(ClusterGeometry.forTile(587, 696), theme))
            assertEquals(theme, ui.getField(4).varintList.single())
        }
        assertEquals(0L, ClusterSinkProbe.THEME_AUTOMATIC)
        assertEquals(1L, ClusterSinkProbe.THEME_LIGHT)
        assertEquals(2L, ClusterSinkProbe.THEME_DARK)
    }

    @Test fun `the session knows what it declared and when`() {
        val layout = ClusterGeometry.forTile(879, 688)
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 5_000, layout = layout, theme = ClusterSinkProbe.THEME_AUTOMATIC)
        assertEquals(layout, ClusterSinkProbe.declaredLayout)
        assertEquals(1_500L, ClusterSinkProbe.declaredAgoMs(6_500))
        assertEquals(879 to 688, ClusterVideo.picture)
        ClusterSinkProbe.declare(mutableListOf(), enabled = false, nowMs = 9_000)
        assertEquals(null, ClusterSinkProbe.declaredLayout)
        assertEquals(null, ClusterSinkProbe.declaredAgoMs(9_500))
    }

    /**
     * Seen on the car on 2026-11-29: back from a 587x411 tile (800x480 frame) to 587x696 (1280x720),
     * the tile showed a 587x411 area of the new frames. Each session copies its own declared area.
     */
    @Test fun `two sizes in two different frames, one session after the other`() {
        ClusterSinkProbe.declare(mutableListOf(), enabled = true, nowMs = 0, layout = ClusterGeometry.forTile(587, 411),
            theme = ClusterSinkProbe.THEME_AUTOMATIC)
        assertEquals(587 to 411, ClusterVideo.picture)
        assertFalse(ClusterVideo.active)
        ClusterSinkProbe.declare(mutableListOf(), enabled = true, nowMs = 10_000, layout = ClusterGeometry.forTile(587, 696),
            theme = ClusterSinkProbe.THEME_AUTOMATIC)
        assertEquals(587 to 696, ClusterVideo.picture)
        // No decoder of the previous session survives the new declaration.
        assertFalse(ClusterVideo.active)
        assertEquals(ClusterGeometry.forTile(587, 696), ClusterSinkProbe.declaredLayout)
    }

    @Test fun `nothing is declared with the probe off`() {
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = false, nowMs = 0)
        assertTrue(services.isEmpty())
    }

    @Test fun `the main screen is then declared explicitly as display 0, type MAIN`() {
        val main = Control.Service.newBuilder().setId(2).setMediaSinkService(
            Control.Service.MediaSinkService.newBuilder()
                .setAvailableType(com.andrerinas.openheadunit.aap.protocol.proto.Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
        ).build()
        val services = mutableListOf(main)
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 0)
        assertEquals(listOf(2, ClusterSinkProbe.CHANNEL, ClusterSinkProbe.INPUT_CHANNEL), services.map { it.id })
        val sink = WireFields.parseFrom(WireFields.parseFrom(services[0].toByteArray()).getField(3).lengthDelimitedList.single())
        assertEquals(0L, sink.getField(6).varintList.single())
        assertEquals(0L, sink.getField(7).varintList.single())
    }

    @Test fun `the cluster display has its own input source, d-pad keys on display 1`() {
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 0)
        val input = WireFields.parseFrom(WireFields.parseFrom(
            services.first { it.id == ClusterSinkProbe.INPUT_CHANNEL }.toByteArray()).getField(4).lengthDelimitedList.single())
        assertEquals(1L, input.getField(5).varintList.single()) // display_id
        val keys = input.getField(1).let { f ->
            f.varintList.ifEmpty {
                f.lengthDelimitedList.flatMap { b -> val c = com.google.protobuf.CodedInputStream.newInstance(b.toByteArray()); generateSequence { if (c.isAtEnd) null else c.readInt64() }.toList() }
            }
        }
        assertEquals(listOf(19L, 20L, 21L, 22L, 23L), keys)
    }

    /** #86: a smaller map on the cluster is a lower density, in both density fields. */
    @Test fun `the chosen density is declared in both density fields`() {
        val config = WireFields.parseFrom(declared(density = 120).getField(4).lengthDelimitedList.single())
        assertEquals(120L, config.getField(5).varintList.single())
        assertEquals(120L, config.getField(9).varintList.single())
    }

    @Test fun `a listed density is declared as is, any other as 160`() {
        assertEquals(listOf(80, 100, 110, 120, 140, 160, 200, 240), ClusterSinkProbe.MAP_DENSITIES.map { ClusterSinkProbe.density(it) })
        assertEquals(160, ClusterSinkProbe.density(104))
        assertEquals(160, ClusterSinkProbe.density(0))
    }

    /** Sizes kept in percent by 2.2.8-beta16 to beta20 become the nearest listed density. */
    @Test fun `an old size in percent becomes the nearest density`() {
        assertEquals(listOf(80, 80, 100, 120, 140, 160, 200, 240),
            listOf(35, 50, 65, 75, 85, 100, 125, 150).map { ClusterSinkProbe.densityOfPercent(it) })
    }

    @Test fun `forTile declares DISPLAY_TYPE_AUXILIARY, KEYCODE_NAVIGATION, multi-config without touchscreen`() {
        ClusterSinkProbe.resetAuxiliaryFallback()
        val services = mutableListOf<Control.Service>()
        val configs = ClusterGeometry.tileConfigs(1784, 410)
        ClusterSinkProbe.declare(
            services,
            enabled = true,
            nowMs = 100,
            layout = configs.first(),
            theme = ClusterSinkProbe.THEME_AUTOMATIC,
            density = 160,
            forTile = true,
            configs = configs,
        )
        val sinkService = WireFields.parseFrom(services.first { it.id == ClusterSinkProbe.CHANNEL }.toByteArray())
        val sink = WireFields.parseFrom(sinkService.getField(3).lengthDelimitedList.single())
        assertEquals(2L, sink.getField(7).varintList.single()) // DISPLAY_TYPE_AUXILIARY
        assertEquals(65538L, sink.getField(8).varintList.single()) // KEYCODE_NAVIGATION
        assertEquals(2, sink.getField(4).lengthDelimitedList.size) // 1080p + 720p fallback
        assertTrue(ClusterSinkProbe.isAuxiliaryActive)

        val inputService = WireFields.parseFrom(services.first { it.id == ClusterSinkProbe.INPUT_CHANNEL }.toByteArray())
        val input = WireFields.parseFrom(inputService.getField(4).lengthDelimitedList.single())
        assertFalse(input.hasField(2)) // no touchscreen declared for non-interactive AUXILIARY tile
    }

    @Test fun `liveUiConfig omits ui_theme for automatic or protocol under 4_3 and preserves forced themes on 4_3+`() {
        val layout = ClusterGeometry.forTileInFrame(1000, 410, ClusterGeometry.RES_1920x1080)
        val autoCfg = ClusterSinkProbe.liveUiConfig(layout, ClusterSinkProbe.THEME_AUTOMATIC, protocolAtLeast43 = true)
        assertFalse(autoCfg.hasUiTheme())
        assertEquals(460, autoCfg.margins.left)
        assertEquals(460, autoCfg.margins.right)
        assertEquals(335, autoCfg.margins.top)
        assertEquals(335, autoCfg.margins.bottom)

        val darkCfg43 = ClusterSinkProbe.liveUiConfig(layout, ClusterSinkProbe.THEME_DARK, protocolAtLeast43 = true)
        assertTrue(darkCfg43.hasUiTheme())
        assertEquals(2, darkCfg43.uiTheme)

        val darkCfgLegacy = ClusterSinkProbe.liveUiConfig(layout, ClusterSinkProbe.THEME_DARK, protocolAtLeast43 = false)
        assertFalse(darkCfgLegacy.hasUiTheme())
    }

    @Test fun `auxiliary refusal falls back to CLUSTER per phone without downgrading another phone`() {
        ClusterSinkProbe.resetAuxiliaryFallback()
        val configs = ClusterGeometry.tileConfigs(1784, 410)

        // Phone A fails to stream on AUXILIARY for >= MAP_WAIT_MS -> falls back to CLUSTER on next connect.
        ClusterSinkProbe.onPhoneConnected("AA:BB:CC:DD:EE:01")
        val servicesA1 = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(servicesA1, enabled = true, nowMs = 1_000, layout = configs.first(), forTile = true, configs = configs)
        assertEquals(ClusterSinkProbe.DISPLAY_TYPE_AUXILIARY, ClusterSinkProbe.declaredDisplayType)
        ClusterSinkProbe.logSummary(1_000 + ProjectionTilePolicy.MAP_WAIT_MS)

        val servicesA2 = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(servicesA2, enabled = true, nowMs = 20_000, layout = configs.first(), forTile = true, configs = configs)
        assertEquals(ClusterSinkProbe.DISPLAY_TYPE_CLUSTER, ClusterSinkProbe.declaredDisplayType)
        ClusterSinkProbe.logSummary(25_000)

        // Phone B connects next -> still gets AUXILIARY.
        ClusterSinkProbe.onPhoneConnected("AA:BB:CC:DD:EE:02")
        val servicesB = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(servicesB, enabled = true, nowMs = 30_000, layout = configs.first(), forTile = true, configs = configs)
        assertEquals(ClusterSinkProbe.DISPLAY_TYPE_AUXILIARY, ClusterSinkProbe.declaredDisplayType)
        ClusterSinkProbe.logSummary(31_000)

        ClusterSinkProbe.resetAuxiliaryFallback()
        ClusterSinkProbe.onPhoneConnected(null)
    }
}
