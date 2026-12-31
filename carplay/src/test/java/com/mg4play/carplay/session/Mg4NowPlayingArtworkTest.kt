package com.mg4play.carplay.session

import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4NowPlayingArtworkTest {

    @Test
    fun nowPlayingParser_decodesArtworkTransferIdAndPreservesAcrossPlaybackUpdates() {
        val parser = Mg4NowPlayingParser()
        val initial = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                string(1, "Veridis Quo")
                u32(4, 345_000L)
                string(6, "Discovery")
                string(12, "Daft Punk")
                u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 0)
            }
            group(1) {
                u8(0, 1)
                u32(1, 12_000L)
            }
        }

        val delta1 = parser.accept(initial)
        assertNotNull(delta1)
        assertTrue(delta1!!.metadataChanged)
        assertEquals(0, delta1.state.artworkTransferId)

        // Playback-only tick keeps the current artworkTransferId untouched.
        val tick = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(1) {
                u32(1, 20_000L)
            }
        }
        val delta2 = parser.accept(tick)
        assertNotNull(delta2)
        assertFalse(delta2!!.metadataChanged)
        assertTrue(delta2.playbackChanged)
        assertEquals(0, delta2.state.artworkTransferId)

        // Standalone artwork ID update flags metadataChanged while keeping title/artist/album.
        val artOnly = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 15)
            }
        }
        val delta3 = parser.accept(artOnly)
        assertNotNull(delta3)
        assertTrue(delta3!!.metadataChanged)
        assertEquals("Veridis Quo", delta3.state.title)
        assertEquals(15, delta3.state.artworkTransferId)

        // Incremental album/artist update without repeating artwork ID preserves artworkTransferId.
        val incrementalAlbum = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                string(6, "Discovery (Deluxe)")
                string(12, "Daft Punk feat. Romanthony")
            }
        }
        val delta4 = parser.accept(incrementalAlbum)
        assertNotNull(delta4)
        assertTrue(delta4!!.metadataChanged)
        assertEquals(15, delta4.state.artworkTransferId)

        // Early artwork ID arriving BEFORE initial title is preserved when the title arrives.
        val freshParser = Mg4NowPlayingParser()
        freshParser.accept(
            Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
                group(0) { u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 4) }
            },
        )
        val firstTitle = freshParser.accept(
            Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
                group(0) { string(1, "First Song") }
            },
        )
        assertEquals(4, firstTitle!!.state.artworkTransferId)
    }

    @Test
    fun nowPlayingParser_clearsStaleArtworkIdWhenTrackChangesWithoutNewId() {
        val parser = Mg4NowPlayingParser()
        parser.accept(
            Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
                group(0) {
                    string(1, "Track One")
                    string(6, "Album One")
                    string(12, "Artist One")
                    u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 7)
                }
            },
        )
        assertEquals(7, parser.current.artworkTransferId)

        // Track changes without PARAM_ARTWORK_TRANSFER_ID -> stale ID must be cleared.
        val nextTrack = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                string(1, "Track Two")
                string(12, "Artist Two")
            }
        }
        val delta = parser.accept(nextTrack)
        assertNotNull(delta)
        assertTrue(delta!!.metadataChanged)
        assertEquals("Track Two", delta.state.title)
        assertNull(delta.state.artworkTransferId)

        // Track changes WITH a new ID -> updated cleanly.
        val thirdTrack = Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
            group(0) {
                string(1, "Track Three")
                u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 9)
            }
        }
        val delta3 = parser.accept(thirdTrack)
        assertNotNull(delta3)
        assertEquals(9, delta3!!.state.artworkTransferId)

        // reset() clears artworkTransferId.
        assertNull(parser.reset().artworkTransferId)
    }

    @Test
    fun artworkStore_lruEvictionOutOfOrderResolutionAndDefensiveCopies() {
        val store = Mg4ArtworkStore(maxEntries = 3)
        val art1 = byteArrayOf(1, 2, 3)
        val art2 = byteArrayOf(4, 5, 6)
        val art3 = byteArrayOf(7, 8, 9)
        val art4 = byteArrayOf(10, 11, 12)

        // Out-of-order: artwork arrives before NowPlayingUpdate references ID 1.
        store.put(1, art1)
        art1[0] = 99 // Caller mutating original array must not affect store.
        val parser = Mg4NowPlayingParser()
        val delta = parser.accept(
            Iap2Messages.buildRaw(Mg4NowPlayingParser.NOW_PLAYING_UPDATE) {
                group(0) {
                    string(1, "Early Art Song")
                    u8(Mg4NowPlayingParser.PARAM_ARTWORK_TRANSFER_ID, 1)
                }
            },
        )
        val resolved = store.get(delta!!.state.artworkTransferId!!)
        assertArrayEquals(byteArrayOf(1, 2, 3), resolved)
        resolved!![0] = 88 // Caller mutating returned copy must not affect store.
        assertArrayEquals(byteArrayOf(1, 2, 3), store.get(1))

        // Fill store to capacity (1, 2, 3), touch 1 so 2 becomes LRU, then insert 4 -> 2 is evicted.
        store.put(2, art2)
        store.put(3, art3)
        assertNotNull(store.get(1))
        store.put(4, art4)

        assertEquals(3, store.size())
        assertNotNull(store.get(1))
        assertNull(store.get(2))
        assertNotNull(store.get(3))
        assertNotNull(store.get(4))

        // Empty put or remove deletes entry; clear removes all.
        store.put(3, ByteArray(0))
        assertNull(store.get(3))
        store.remove(4)
        assertNull(store.get(4))
        store.clear()
        assertEquals(0, store.size())

        // Small artwork passes straight through compressToJpegIfNeeded without decoding.
        assertArrayEquals(byteArrayOf(4, 5, 6), Mg4ArtworkStore.compressToJpegIfNeeded(art2))
        assertArrayEquals(ByteArray(0), Mg4ArtworkStore.compressToJpegIfNeeded(ByteArray(0)))
    }
}
