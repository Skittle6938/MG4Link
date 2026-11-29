package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.google.protobuf.UnknownFieldSet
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

    private fun declared(): UnknownFieldSet {
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 0)
        val service = UnknownFieldSet.parseFrom(services.first { it.id == ClusterSinkProbe.CHANNEL }.toByteArray())
        assertEquals(ClusterSinkProbe.CHANNEL.toLong(), service.getField(1).varintList.single())
        return UnknownFieldSet.parseFrom(service.getField(3).lengthDelimitedList.single())
    }

    @Test fun `a cluster video sink with display id 1, no audio type and not marked for calls`() {
        val sink = declared()
        assertEquals(1L, sink.getField(7).varintList.single()) // display_type CLUSTER
        assertEquals(1L, sink.getField(6).varintList.single()) // display_id
        assertFalse(sink.hasField(2)) // audio_type
        assertFalse(sink.hasField(5)) // available_while_in_call
    }

    @Test fun `the video configuration carries 1280x720, 30 fps, densities, viewing distance and a UI config`() {
        val config = UnknownFieldSet.parseFrom(declared().getField(4).lengthDelimitedList.single())
        assertEquals(2L, config.getField(1).varintList.single()) // 1280x720, aa-proxy-rs default
        assertEquals(2L, config.getField(2).varintList.single()) // 30 fps
        assertEquals(160L, config.getField(5).varintList.single()) // density
        assertEquals(0L, config.getField(6).varintList.single()) // decoder_additional_depth
        assertEquals(300L, config.getField(7).varintList.single()) // viewing_distance
        assertEquals(10000L, config.getField(8).varintList.single()) // pixel_aspect_ratio_e4
        assertEquals(160L, config.getField(9).varintList.single()) // real_density
        assertTrue(config.hasField(11)) // ui_config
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
        val sink = UnknownFieldSet.parseFrom(UnknownFieldSet.parseFrom(services[0].toByteArray()).getField(3).lengthDelimitedList.single())
        assertEquals(0L, sink.getField(6).varintList.single())
        assertEquals(0L, sink.getField(7).varintList.single())
    }

    @Test fun `the cluster display has its own input source, d-pad keys on display 1`() {
        val services = mutableListOf<Control.Service>()
        ClusterSinkProbe.declare(services, enabled = true, nowMs = 0)
        val input = UnknownFieldSet.parseFrom(UnknownFieldSet.parseFrom(
            services.first { it.id == ClusterSinkProbe.INPUT_CHANNEL }.toByteArray()).getField(4).lengthDelimitedList.single())
        assertEquals(1L, input.getField(5).varintList.single()) // display_id
        val keys = input.getField(1).let { f ->
            f.varintList.ifEmpty {
                f.lengthDelimitedList.flatMap { b -> val c = com.google.protobuf.CodedInputStream.newInstance(b.toByteArray()); generateSequence { if (c.isAtEnd) null else c.readInt64() }.toList() }
            }
        }
        assertEquals(listOf(19L, 20L, 21L, 22L, 23L), keys)
    }
}
