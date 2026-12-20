package com.andrerinas.openheadunit.aap

import android.content.Context
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.decoder.MicRecorder
import com.andrerinas.openheadunit.aap.protocol.proto.MediaPlayback
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

internal class AapMessageHandlerType(
        private val transport: AapTransport,
        recorder: MicRecorder,
        private val aapAudio: AapAudio,
        private val aapVideo: AapVideo,
        settings: Settings,
        context: Context,
        onAaMediaMetadata: ((MediaPlayback.MediaMetaData) -> Unit)? = null,
        onAaPlaybackStatus: ((MediaPlayback.MediaPlaybackStatus) -> Unit)? = null) : AapMessageHandler {

    private val aapControl: AapControl = AapControlGateway(transport, recorder, aapAudio, settings, context)
    private val mediaPlayback = AapMediaPlayback(onAaMediaMetadata, onAaPlaybackStatus)
    private val aapNavigation = AapNavigation(context, settings, alive = { transport.isAlive })

    @Throws(AapMessageHandler.HandleException::class)
    override fun handle(message: AapMessage) {

        // Every decrypted inbound message passes through here, on every channel, which makes this
        // the one place that can say the link is alive rather than just that the picture is moving.
        // See AapTransport.lastMessageReceivedMs for why that distinction matters.
        transport.noteMessageReceived()

        // Test-mode cluster sink (#77): its own channel, never the main video path.
        if (ClusterSinkProbe.owns(message.channel) &&
            ClusterSinkProbe.handle(message, transport, android.os.SystemClock.elapsedRealtime())) return

        val msgType = message.type
        val flags = message.flags

        // 1. Try processing as Video stream first (ID_VID)
        // High priority for the smoothest possible display.
        if (message.channel == Channel.ID_VID) {
             if (aapVideo.process(message)) {
                 // Send ACK AFTER processing
                 if (msgType == 0 || msgType == 1) {
                     transport.sendMediaAck(message.channel)
                 }
                 return
             }
        }

        // 2. Try processing as Audio stream (Speech, System, Media)
        if (message.isAudio) {
            if (aapAudio.process(message)) {
                // A chunk a track took is acked by that track once it leaves its queue; anything
                // else is acked now.
                if ((msgType == 0 || msgType == 1) && !aapAudio.lastChunkAckDeferred) {
                    transport.sendMediaAck(message.channel)
                }
                return
            }
        }

        // 3. Media Playback Status (separate channel). A continuation fragment of the title and
        // cover has no type of its own: its first two bytes are cover art, and when they read as a
        // control type (0..31) the fragment went to the control path and the title was lost (#28).
        if (message.channel == Channel.ID_MPB && (msgType > 31 || mediaPlayback.takesContinuation(flags.toInt()))) {
            mediaPlayback.process(message)
            return
        }

        // 4. Navigation (turn-by-turn from any AA nav app). A message cut in fragments (the route,
        // at protocol 7.0) is put back together first; its pieces never go anywhere else.
        if (aapNavigation.processFragment(message)) return

        // Process only payload messages on NAV channel (>31).
        // Control/handshake messages on NAV channel must pass through to AapControl.
        if (message.channel == Channel.ID_NAV && msgType > 31) {
            if (aapNavigation.process(message)) {
                return
            }
        }

        // 5. Control Message Fallback
        if (msgType in 0..31 || msgType in 32768..32799 || msgType in 65504..65535) {
            try {
                aapControl.execute(message)
            } catch (e: Exception) {
                AppLog.e(e)
                throw AapMessageHandler.HandleException(e)
            }
        } else {
            AppLog.e("Unknown msg_type: %d, flags: %d, channel: %d", msgType, flags, message.channel)
        }
    }
}
