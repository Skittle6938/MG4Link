package com.andrerinas.openheadunit.aap.protocol

import android.media.AudioManager
import com.andrerinas.openheadunit.aap.GuidanceRate
import com.andrerinas.openheadunit.aap.protocol.proto.Media

import com.andrerinas.openheadunit.decoder.AudioDecoder

object AudioConfigs {
    /**
     * The guidance voice's rate for this session, as the phone is told in the service discovery
     * (see [GuidanceRate]); the track that plays the channel is opened at the same rate.
     */
    @Volatile
    var guidanceSampleRate = GuidanceRate.STANDARD

    fun stream(channel: Int, separateAudioStreams: Boolean = true) : Int
    {
        if (separateAudioStreams) {
            return when(channel) {
                Channel.ID_AU1 -> AudioManager.STREAM_VOICE_CALL
                Channel.ID_AU2 -> AudioManager.STREAM_NOTIFICATION
                else -> AudioManager.STREAM_MUSIC
            }
        }
        return AudioManager.STREAM_MUSIC
    }

    fun get(channel: Int): Media.AudioConfiguration = when (channel) {
        Channel.ID_AUD -> media
        Channel.ID_AU1 -> if (guidanceSampleRate == GuidanceRate.HIGH) guidanceHigh else voice
        else -> voice
    }

    private fun config(rate: Int, channels: Int): Media.AudioConfiguration =
        Media.AudioConfiguration.newBuilder().apply {
            sampleRate = rate
            numberOfBits = 16
            numberOfChannels = channels
        }.build()

    private val media = config(AudioDecoder.SAMPLE_RATE_HZ_48, 2)

    // System sounds always, and the guidance voice when 48 kHz is off or was refused: 16 kHz mono.
    // The phone no longer connected when system sounds were announced at 48 kHz too
    // (2.1.0-beta9/10, 2026-10-28).
    private val voice = config(AudioDecoder.SAMPLE_RATE_HZ_16, 1)

    // The guidance voice as the car's own Android Auto announces it: 48 kHz mono (#85).
    private val guidanceHigh = config(GuidanceRate.HIGH, 1)
}
