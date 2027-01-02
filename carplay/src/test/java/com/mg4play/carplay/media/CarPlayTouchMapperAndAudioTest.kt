package com.mg4play.carplay.media

import android.app.Application
import android.media.AudioManager
import android.view.MotionEvent
import com.mg4play.carplay.protocol.airplay.AirPlayHid
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CarPlayTouchMapperAndAudioTest {

    @Before
    fun setUp() {
        CarPlayTouchMapper.resetForTests()
    }

    @After
    fun tearDown() {
        CarPlayTouchMapper.resetForTests()
    }

    @Test
    fun carPlayTouchMapper_tracksSlotsByPointerIdSoLiftingPointer0DoesNotTeleportFinger1() {
        val width = 1000
        val height = 500

        // 1. Finger A (pointerId=10) goes down -> slot 0.
        val evDown = motionEvent(
            action = MotionEvent.ACTION_DOWN,
            pointers = listOf(Pointer(id = 10, x = 200f, y = 100f)),
        )
        val c1 = CarPlayTouchMapper.contacts(evDown, width, height)
        evDown.recycle()
        assertEquals(1, c1.size)
        assertEquals(0, c1[0].id)
        assertEquals(0.2, c1[0].x, 1e-4)
        assertEquals(0.2, c1[0].y, 1e-4)
        assertTrue(c1[0].down)

        // 2. Finger B (pointerId=20) goes down -> slot 1.
        val evPointerDown = motionEvent(
            action = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            pointers = listOf(
                Pointer(id = 10, x = 200f, y = 100f),
                Pointer(id = 20, x = 800f, y = 400f),
            ),
        )
        val c2 = CarPlayTouchMapper.contacts(evPointerDown, width, height)
        evPointerDown.recycle()
        assertEquals(2, c2.size)
        assertEquals(0, c2[0].id)
        assertTrue(c2[0].down)
        assertEquals(1, c2[1].id)
        assertTrue(c2[1].down)

        // 3. Finger A (pointerIndex=0, pointerId=10) lifts while Finger B stays down.
        val evPointerUp = motionEvent(
            action = MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            pointers = listOf(
                Pointer(id = 10, x = 200f, y = 100f),
                Pointer(id = 20, x = 800f, y = 400f),
            ),
        )
        val c3 = CarPlayTouchMapper.contacts(evPointerUp, width, height)
        evPointerUp.recycle()
        assertEquals(2, c3.size)
        assertEquals(0, c3[0].id)
        assertFalse("Slot 0 must report UP when finger A lifts", c3[0].down)
        assertEquals(1, c3[1].id)
        assertTrue("Slot 1 must stay DOWN when finger A lifts", c3[1].down)

        // 4. Finger B moves alone -> Android places pointerId=20 at pointerIndex=0!
        //    CarPlayTouchMapper MUST keep pointerId=20 in slot 1 (NEVER teleport to slot 0).
        val evMoveRemaining = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            pointers = listOf(Pointer(id = 20, x = 700f, y = 350f)),
        )
        val c4 = CarPlayTouchMapper.contacts(evMoveRemaining, width, height)
        evMoveRemaining.recycle()
        assertEquals(1, c4.size)
        assertEquals("Remaining finger B must keep HID slot 1", 1, c4[0].id)
        assertEquals(0.7, c4[0].x, 1e-4)
        assertEquals(0.7, c4[0].y, 1e-4)
        assertTrue(c4[0].down)

        // Verify HID report puts finger B in slot 1 bytes [6..11] and leaves slot 0 [0..5] UP.
        val scaled = c4.map { it.copy(x = it.x * width, y = it.y * height) }
        val report = AirPlayHid.touchReport(scaled)
        assertEquals(0, report[1].toInt() and 0xff) // slot 0 UP
        assertEquals(1, report[7].toInt() and 0xff) // slot 1 DOWN
        assertEquals(700, (report[8].toInt() and 0xff) or ((report[9].toInt() and 0xff) shl 8))
        assertEquals(350, (report[10].toInt() and 0xff) or ((report[11].toInt() and 0xff) shl 8))

        // 5. Finger B lifts -> slot 1 UP, then next gesture starts fresh at slot 0.
        val evUp = motionEvent(
            action = MotionEvent.ACTION_UP,
            pointers = listOf(Pointer(id = 20, x = 700f, y = 350f)),
        )
        val c5 = CarPlayTouchMapper.contacts(evUp, width, height)
        evUp.recycle()
        assertEquals(1, c5.size)
        assertEquals(1, c5[0].id)
        assertFalse(c5[0].down)

        val evNextDown = motionEvent(
            action = MotionEvent.ACTION_DOWN,
            pointers = listOf(Pointer(id = 30, x = 500f, y = 250f)),
        )
        val c6 = CarPlayTouchMapper.contacts(evNextDown, width, height)
        evNextDown.recycle()
        assertEquals(1, c6.size)
        assertEquals(0, c6[0].id)
        assertTrue(c6[0].down)
    }

    @Test
    fun mg4CarPlayAudioSink_handlesFocusCanDuckAndAirPlayDuckAudioIndependentlyAndAcceptsOpusDtx() {
        val app = RuntimeEnvironment.getApplication()
        val sink = Mg4CarPlayAudioSink(app)
        try {
            assertFalse(sink.isMediaDucked)
            assertEquals(Mg4CarPlayAudioSink.FULL_VOLUME, sink.currentMediaVolume, 1e-6f)

            // Focus CAN_DUCK ducks MEDIA volume.
            sink.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(sink.isMediaDucked)
            assertEquals(Mg4CarPlayAudioSink.DUCKED_VOLUME, sink.currentMediaVolume, 1e-6f)

            // AirPlay duckAudio overlaps cleanly; releasing focus does NOT unduck while AirPlay duck is active.
            sink.setAirPlayDucked(true, 0.5)
            sink.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(sink.isMediaDucked)
            assertEquals(Mg4CarPlayAudioSink.DUCKED_VOLUME, sink.currentMediaVolume, 1e-6f)

            // AirPlay unduckAudio restores full volume once both duck sources are clear.
            sink.setAirPlayDucked(false, 0.25)
            assertFalse(sink.isMediaDucked)
            assertEquals(Mg4CarPlayAudioSink.FULL_VOLUME, sink.currentMediaVolume, 1e-6f)

            // RFC 6716 1-3 byte Opus DTX frames must be accepted; only 0-byte payloads skipped.
            assertFalse(Mg4CarPlayAudioSink.isValidOpusPayload(ByteArray(0)))
            assertTrue(Mg4CarPlayAudioSink.isValidOpusPayload(byteArrayOf(0xf8.toByte())))
            assertTrue(Mg4CarPlayAudioSink.isValidOpusPayload(byteArrayOf(0xf8.toByte(), 0x01)))
            assertTrue(Mg4CarPlayAudioSink.isValidOpusPayload(byteArrayOf(0xf8.toByte(), 0x01, 0x02)))
            assertTrue(Mg4CarPlayAudioSink.isValidOpusPayload(ByteArray(20)))
        } finally {
            sink.close()
        }
    }

    @Test
    fun mg4CarPlayMediaSink_tracksRecoveryInFlightIndependentlyAcrossStreams110And111() {
        val app = RuntimeEnvironment.getApplication()
        val mediaSink = Mg4CarPlayMediaSink(app)
        val mainEntered = CountDownLatch(1)
        val releaseMain = CountDownLatch(1)
        val altRan = CountDownLatch(1)
        val mainCalls = AtomicInteger(0)
        val altCalls = AtomicInteger(0)

        try {
            mediaSink.setVideoRecoveryHandler(Mg4CarPlayMediaSink.STREAM_TYPE_MAIN_SCREEN) {
                mainCalls.incrementAndGet()
                mainEntered.countDown()
                releaseMain.await(2, TimeUnit.SECONDS)
            }
            mediaSink.setVideoRecoveryHandler(Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN) {
                altCalls.incrementAndGet()
                altRan.countDown()
            }

            // Trigger main (110) recovery; while it is still in-flight, request alt (111) recovery.
            mediaSink.requestKeyFrame(Mg4CarPlayMediaSink.STREAM_TYPE_MAIN_SCREEN)
            assertTrue(mainEntered.await(2, TimeUnit.SECONDS))

            // Duplicate 110 request while 110 is in-flight is deduplicated, but 111 is NOT blocked.
            mediaSink.requestKeyFrame(Mg4CarPlayMediaSink.STREAM_TYPE_MAIN_SCREEN)
            mediaSink.requestKeyFrame(Mg4CarPlayMediaSink.STREAM_TYPE_ALT_SCREEN)

            releaseMain.countDown()
            assertTrue("Alt-screen (111) keyframe request must not be dropped by 110's recovery flag", altRan.await(2, TimeUnit.SECONDS))
            assertEquals(1, mainCalls.get())
            assertEquals(1, altCalls.get())

            // Verify onAudioDuckChanged / onAudioFocusChange wire into Mg4CarPlayAudioSink.
            mediaSink.onAudioDuckChanged(true, 0.5)
            assertTrue(mediaSink.isMediaDucked)
            mediaSink.onAudioDuckChanged(false, 0.2)
            assertFalse(mediaSink.isMediaDucked)
            mediaSink.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(mediaSink.isMediaDucked)
            mediaSink.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertFalse(mediaSink.isMediaDucked)
        } finally {
            mediaSink.close()
        }
    }

    private data class Pointer(val id: Int, val x: Float, val y: Float)

    private fun motionEvent(action: Int, pointers: List<Pointer>): MotionEvent {
        val props = Array(pointers.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointers[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointers.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = pointers[i].x
                y = pointers[i].y
                pressure = 1.0f
                size = 1.0f
            }
        }
        return MotionEvent.obtain(
            1_000L,
            1_010L,
            action,
            pointers.size,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            0,
            0,
        )
    }
}
