package com.mg4play.carplay

import android.app.Application
import android.os.Binder
import android.os.Parcel
import java.util.Collections
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AllgoCarPlayMediaBridgeTest {

    private sealed class Tx {
        data class SessionStatus(val active: Boolean) : Tx()
        data class Metadata(
            val title: String,
            val album: String,
            val artist: String,
            val art: ByteArray,
            val durationMs: Int,
        ) : Tx()
        data class Playback(val state: Int, val positionSec: Int) : Tx()
    }

    @Test
    fun cachesEarlyMetadataAndSession12ArtworkAndPlaybackAndReplaysOnSessionStarted() {
        val app = RuntimeEnvironment.getApplication()
        val recorded = Collections.synchronizedList(mutableListOf<Tx>())
        val fakeService = recordingRemoteUiBinder(recorded)
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            AllgoCarPlayMediaBridge.COMPONENT,
            fakeService,
        )

        val bridge = AllgoCarPlayMediaBridge(app)
        try {
            val earlyArt = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x11, 0x22, 0x33)

            // Early iAP2 0x5001 + Session 12 artwork arriving BEFORE AirPlay RECORD / sessionStarted().
            bridge.metadataWithRawArt(
                title = "Initial Track",
                artist = "Initial Artist",
                album = "Initial Album",
                rawArtBytes = earlyArt,
                durationMs = 215_000L,
            )
            bridge.playback(isPlaying = true, positionSec = 17)
            assertTrue(bridge.flushForTests())
            assertTrue("Nothing may be sent to RemoteUI before sessionStarted()", recorded.isEmpty())

            // Now AirPlay RECORD triggers sessionStarted() -> Robolectric binds & replays cached state.
            bridge.sessionStarted()
            assertTrue(bridge.flushForTests())
            Shadows.shadowOf(app.mainLooper).idle()
            assertTrue(bridge.flushForTests())

            val statuses = recorded.filterIsInstance<Tx.SessionStatus>()
            assertTrue("Expected TX_SESSION_STATUS(true)", statuses.any { it.active })

            val metas = recorded.filterIsInstance<Tx.Metadata>()
            assertTrue("Expected replayed early metadata", metas.isNotEmpty())
            val meta = metas.last()
            assertEquals("Initial Track", meta.title)
            assertEquals("Initial Artist", meta.artist)
            assertEquals("Initial Album", meta.album)
            assertArrayEquals(earlyArt, meta.art)
            assertEquals(215_000, meta.durationMs)

            val playbacks = recorded.filterIsInstance<Tx.Playback>()
            assertTrue("Expected replayed early playback state", playbacks.isNotEmpty())
            assertEquals(AllgoCarPlayMediaBridge.STATE_PLAYING, playbacks.last().state)
            assertEquals(17, playbacks.last().positionSec)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun sessionEndedBeforeSessionStartedClearsStaleEarlyCache() {
        val app = RuntimeEnvironment.getApplication()
        val recorded = Collections.synchronizedList(mutableListOf<Tx>())
        val fakeService = recordingRemoteUiBinder(recorded)
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            AllgoCarPlayMediaBridge.COMPONENT,
            fakeService,
        )

        val bridge = AllgoCarPlayMediaBridge(app)
        try {
            bridge.metadataWithRawArt(
                title = "Stale BT Track",
                artist = "Stale Artist",
                album = "Stale Album",
                rawArtBytes = byteArrayOf(1, 2, 3),
                durationMs = 60_000L,
            )
            bridge.playback(isPlaying = true, positionSec = 9)
            bridge.sessionEnded()
            assertTrue(bridge.flushForTests())

            bridge.sessionStarted()
            assertTrue(bridge.flushForTests())
            Shadows.shadowOf(app.mainLooper).idle()
            assertTrue(bridge.flushForTests())

            assertTrue(recorded.filterIsInstance<Tx.SessionStatus>().any { it.active })
            assertTrue(
                "Stale pre-session metadata must be cleared by sessionEnded()",
                recorded.filterIsInstance<Tx.Metadata>().isEmpty(),
            )
            assertTrue(
                "Stale pre-session playback must be cleared by sessionEnded()",
                recorded.filterIsInstance<Tx.Playback>().isEmpty(),
            )
        } finally {
            bridge.close()
        }
    }

    private fun recordingRemoteUiBinder(out: MutableList<Tx>): Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(AllgoCarPlayMediaBridge.DESCRIPTOR)
            when (code) {
                AllgoCarPlayMediaBridge.TX_SESSION_STATUS -> {
                    out += Tx.SessionStatus(data.readInt() != 0)
                }
                AllgoCarPlayMediaBridge.TX_METADATA -> {
                    assertEquals(1, data.readInt())
                    val title = data.readString().orEmpty()
                    val album = data.readString().orEmpty()
                    val artist = data.readString().orEmpty()
                    data.readInt() // artLen
                    data.readInt() // artLen
                    val art = data.createByteArray() ?: ByteArray(0)
                    data.readString() // playlist
                    val durationMs = data.readInt()
                    data.readInt() // rating
                    out += Tx.Metadata(title, album, artist, art, durationMs)
                }
                AllgoCarPlayMediaBridge.TX_PLAYBACK -> {
                    assertEquals(1, data.readInt())
                    val state = data.readInt()
                    data.readString() // mediaSource
                    val positionSec = data.readInt()
                    out += Tx.Playback(state, positionSec)
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            reply?.writeNoException()
            return true
        }
    }
}
