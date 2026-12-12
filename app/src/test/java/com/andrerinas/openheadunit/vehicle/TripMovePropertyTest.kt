package com.andrerinas.openheadunit.vehicle

import android.app.Application
import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.bytes
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #14's lost trips as properties: trips were deleted from the car once their copy read back from
 * the write cache, and a stick pulled out before the flush kept corrupt copies. No unit test can cut
 * the power; what it can hold is the rule around it: a trip leaves the car only for an exact copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class TripMovePropertyTest {

    @get:Rule val folder = TemporaryFolder()

    @Test fun `a copy holds the trip byte for byte, whatever was on the stick before`() {
        forAll({ r -> r.bytes(70_000) to r.orNull(3) { r.bytes(100_000) } }, cases = 200) { (trip, before) ->
            val car = folder.newFile().apply { writeBytes(trip) }
            val stick = File(folder.newFolder(), car.name)
            before?.let { stick.writeBytes(it) }
            assertTrue(TripRecorder.copySynced(car, stick))
            assertArrayEquals(trip, stick.readBytes())
        }
    }

    @Test fun `a trip of the same hour moved later keeps the first one on the stick`() {
        forAll({ r -> List(r.intIn(2..4)) { r.bytes(3_000) } }, cases = 100) { trips ->
            val car = folder.newFolder()
            val stick = folder.newFolder()
            // Each one recorded after the previous left the car, so all under the same name.
            for (bytes in trips) {
                val file = File(car, "trip_2026-12-12_14.json").apply { writeBytes(bytes) }
                assertEquals(1, TripRecorder.moveAll(listOf(file), stick))
            }
            val kept = stick.listFiles()!!.map { it.readBytes().toList() }.toSet()
            assertEquals(trips.map { it.toList() }.toSet(), kept)
        }
    }

    @Test fun `no trip is ever lost - it stays on the car until the stick holds it exactly`() {
        // The copy that fails (or none): its place on the stick is taken, so writing it fails.
        forAll({ r -> List(r.intIn(0..6)) { r.bytes(5_000) } to r.intIn(0..7) }, cases = 300) { (trips, failAt) ->
            val car = folder.newFolder()
            val stick = folder.newFolder()
            val files = trips.mapIndexed { i, bytes -> File(car, "trip_$i.json").apply { writeBytes(bytes) } }
            if (failAt < trips.size) File(stick, "trip_$failAt.json").mkdir()
            val moved = TripRecorder.moveAll(files, stick)
            trips.forEachIndexed { i, bytes ->
                val onCar = File(car, "trip_$i.json")
                val onStick = File(stick, "trip_$i.json")
                assertTrue(onCar.isFile && onCar.readBytes().contentEquals(bytes) || onStick.isFile && onStick.readBytes().contentEquals(bytes))
                // Moved means gone from the car; not moved means left as it was.
                assertEquals(failAt >= trips.size || i < failAt, !onCar.exists())
            }
            if (failAt < trips.size) assertNull(moved) else assertEquals(trips.size, moved)
        }
    }
}
