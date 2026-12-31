package com.mg4play.carplay.media

import android.media.AudioAttributes
import android.media.AudioManager
import com.evsuite.hardware.saic.SaicCarAudioSource
import com.mg4play.carplay.protocol.airplay.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4CarPlayMediaTest {

    @Test
    fun audioRouting_mapsEveryCarPlayStreamToNativeSaicDspBus() {
        val media = Mg4CarPlayAudioRouting.classify(100, "media")
        assertEquals(Mg4CarPlayAudioBus.MEDIA, media.bus)
        assertEquals(AudioAttributes.USAGE_MEDIA, media.usage)
        assertEquals(SaicCarAudioSource.SRC_CARPLAY, media.saicSourceType)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, media.focusGain)
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, media.minBufferMs)

        val mainHigh = Mg4CarPlayAudioRouting.classify(102, "default")
        assertEquals(Mg4CarPlayAudioBus.MEDIA, mainHigh.bus)
        assertEquals(SaicCarAudioSource.SRC_CARPLAY, mainHigh.saicSourceType)

        val altNav = Mg4CarPlayAudioRouting.classify(101, "default")
        assertEquals(Mg4CarPlayAudioBus.NAVIGATION, altNav.bus)
        assertEquals(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, altNav.usage)
        assertEquals(SaicCarAudioSource.SRC_CARPLAY_NAVI, altNav.saicSourceType)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, altNav.focusGain)
        assertTrue(altNav.minBufferMs >= 210)

        val phone = Mg4CarPlayAudioRouting.classify(100, "telephony")
        assertEquals(Mg4CarPlayAudioBus.TELEPHONY, phone.bus)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, phone.usage)
        assertEquals(SaicCarAudioSource.SRC_CARPLAY_PHONE, phone.saicSourceType)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, phone.focusGain)

        val siri = Mg4CarPlayAudioRouting.classify(100, "speechRecognition")
        assertEquals(Mg4CarPlayAudioBus.SIRI, siri.bus)
        assertEquals(AudioAttributes.USAGE_ASSISTANT, siri.usage)
        assertNull(siri.saicSourceType)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, siri.focusGain)

        val alert = Mg4CarPlayAudioRouting.classify(100, "alert")
        assertEquals(Mg4CarPlayAudioBus.ALERT, alert.bus)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, alert.usage)
        assertNull(alert.saicSourceType)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, alert.focusGain)
    }

    @Test
    fun decoderConfigLadder_enablesMtkNoReorderOnlyForZeroReorderH264OnApi28() {
        val mtkTiers = DecoderConfigLadder.tiers(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            sdkInt = 28,
            advertisesLowLatencyFeature = false,
            lowLatencyRequested = false,
            mtkNoReorder = true,
        )
        assertEquals(2, mtkTiers.size)
        assertEquals("mtk-no-reorder", mtkTiers[0].label)
        assertEquals(1, mtkTiers[0].integerKeys[DecoderConfigLadder.MTK_NO_REORDER])
        assertEquals(DecoderConfigLadder.NO_OPTIONAL_KEYS, mtkTiers[1])

        val conservative = DecoderConfigLadder.tiers(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            sdkInt = 28,
            advertisesLowLatencyFeature = false,
            lowLatencyRequested = false,
            mtkNoReorder = false,
        )
        assertEquals(listOf(DecoderConfigLadder.NO_OPTIONAL_KEYS), conservative)

        val baselineSps = ParameterSetInspector.H264Sps(
            profileIdc = 66,
            levelIdc = 40,
            picOrderCntType = 2,
            maxNumRefFrames = 1,
            width = 1280,
            height = 720,
            vuiPresent = false,
            bitstreamRestrictionPresent = false,
            maxNumReorderFrames = null,
            maxDecFrameBuffering = null,
        )
        assertTrue(DecoderConfigLadder.isZeroReorderH264(baselineSps))

        val highWithBFrames = baselineSps.copy(profileIdc = 100, picOrderCntType = 0, maxNumReorderFrames = 2)
        assertFalse(DecoderConfigLadder.isZeroReorderH264(highWithBFrames))
    }

    @Test
    fun codecInputSizePolicy_macroblockAligns720pBelow2MbCap() {
        val size = CodecInputSizePolicy.maxInputSizeFor(1280, 720, 2 * 1024 * 1024)
        assertEquals(691_200, size)
        assertEquals(CodecInputSizePolicy.MIN_INPUT_SIZE_BYTES, CodecInputSizePolicy.maxInputSizeFor(320, 240, 2 * 1024 * 1024))
    }

    @Test
    fun videoReferenceChain_blocksNonIdrUntilRandomAccessAndQueueEmitsResyncOnOverflow() {
        val chain = VideoReferenceChain()
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9a.toByte())
        val idrFrame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
        assertFalse(chain.accepts(pFrame, VideoCodec.H264))
        assertTrue(chain.accepts(idrFrame, VideoCodec.H264))
        chain.onQueued()
        assertTrue(chain.accepts(pFrame, VideoCodec.H264))

        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 1024)
        queue.offer(VideoJob.Frame(ByteArray(16)))
        queue.offer(VideoJob.Frame(ByteArray(16)))
        queue.offer(VideoJob.Frame(ByteArray(16))) // triggers Resync
        assertTrue(queue.poll(10) is VideoJob.Resync)
        assertTrue(queue.poll(10) is VideoJob.Frame)
    }

    @Test
    fun mediaCodecSupport_adtsAndAvccHelpersWork() {
        val adts = MediaCodecSupport.adtsFrame(byteArrayOf(1, 2, 3), 48_000, 2)
        assertEquals(10, adts.size)
        assertEquals(0xff.toByte(), adts[0])
        assertEquals(0xf1.toByte(), adts[1])

        val avcc = byteArrayOf(0, 0, 0, 2, 0x65, 0x01)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x01), MediaCodecSupport.toAnnexB(avcc))

        // RFC 3640 single-AU header (length=3 -> 3<<3 = 0x0018) is stripped cleanly.
        val rfc3640 = byteArrayOf(0x00, 0x10, 0x00, 0x18, 0x21, 0x10, 0x55)
        assertArrayEquals(byteArrayOf(0x21, 0x10, 0x55), MediaCodecSupport.extractAacAccessUnit(rfc3640))

        // Raw CarPlay MainHighAudio AAC-LC access unit passes through untouched.
        val rawAac = byteArrayOf(0x21, 0x10, 0x55, 0x77, 0x99.toByte())
        assertArrayEquals(rawAac, MediaCodecSupport.extractAacAccessUnit(rawAac))
    }

    @Test
    fun mediaAudioBuffer_clampsStartBelowRealCapacity() {
        val plan = MediaAudioBuffer.plan(
            isMedia = true,
            sampleRate = 48_000,
            channels = 2,
            minBufferBytes = 16_384,
            mediaMillis = 750,
        )
        assertTrue(plan.trackBufferBytes > plan.startBytes)
        val clamped = MediaAudioBuffer.startBytesFor(plan.startBytes, actualCapacityBytes = 32_768, writeChunkBytes = 2_048)
        assertEquals(30_720, clamped)
    }
}
