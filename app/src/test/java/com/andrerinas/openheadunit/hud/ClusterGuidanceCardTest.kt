package com.andrerinas.openheadunit.hud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.andrerinas.openheadunit.hud.RouteStops.Charge
import com.andrerinas.openheadunit.hud.RouteStops.Stop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [33], qualifiers = "fr")
class ClusterGuidanceCardTest {
    private val clock: (Long) -> String = { "${it / 60_000 / 60}:${"%02d".format(it / 60_000 % 60)}" }

    private fun state(stops: List<Stop>?) = ClusterGuidanceCard.State(33, 2, 270, false, 450, "Rond-point",
        "Avenue de la République", stops, 210_000, 7_800, 31)

    private val route = listOf(
        Stop(120_000, 4_200, 18, false, "Aire de service Nord", "A6", Charge(70, 1_500, 150)),
        Stop(60_000, 2_400, 40, false, "Aire Sud", "A6", Charge(60, 900, 150)),
        Stop(40_000, 1_800, 35, false, "Ville", "Rue", null),
        Stop(87_000, 3_000, 31, true, "Gare", "Paris", null),
    )

    @Test fun `the next charge in full, the stops left out, then the destination with the times added up`() {
        val (rows, hidden) = ClusterGuidanceCard.rows(state(route), 0L, clock, "Destination")
        assertEquals(2, rows.size)
        assertEquals(2, hidden)
        assertEquals(ClusterGuidanceCard.Kind.CHARGE, rows[0].kind)
        assertEquals("1 h 10 · 120 km · 1:10", rows[0].figures)
        assertEquals(70, rows[0].departurePercent)
        // 4200 + 1500 + 2400 + 900 + 1800 + 3000 s = 3 h 50 after now.
        assertEquals("Destination", rows[1].title)
        assertEquals("50 min · 87 km · 3:50", rows[1].figures)
        assertEquals(31, rows[1].arrivalPercent)
    }

    @Test fun `unknown travel or charging time prevents a misleading downstream clock`() {
        val first = route.first()
        for (incomplete in listOf(first.copy(legSeconds = null),
                first.copy(charge = first.charge!!.copy(chargeSeconds = null)))) {
            val (rows, _) = ClusterGuidanceCard.rows(state(listOf(incomplete, route.last())), 0L, clock, "Destination")
            assertEquals("50 min · 87 km", rows.last().figures)
            assertEquals(31, rows.last().arrivalPercent)
            if (incomplete.legSeconds != null) assertTrue(rows.first().figures.endsWith("1:10"))
        }
    }

    @Test fun `missing time at a hidden stop only hides later arrival clocks`() {
        val stops = route.toMutableList().apply { this[1] = this[1].copy(legSeconds = null) }
        val (rows, _) = ClusterGuidanceCard.rows(state(stops), 0L, clock, "Destination")
        assertEquals("1 h 10 · 120 km · 1:10", rows.first().figures)
        assertEquals("50 min · 87 km", rows.last().figures)
    }

    @Test fun `without Maps' stops, the next stop from the guidance`() {
        val (rows, hidden) = ClusterGuidanceCard.rows(state(null), 0L, clock, "Destination")
        assertEquals(1, rows.size)
        assertEquals(0, hidden)
        assertEquals("2 h 10 · 210 km · 2:10", rows[0].figures)
    }

    @Test fun `roundabout exits leave on the side of the angle, mirrored for clockwise ones`() {
        assertEquals(90.0, ClusterGuidanceCard.exitBearing(90, clockwise = false), 0.0)
        assertEquals(-90.0, ClusterGuidanceCard.exitBearing(90, clockwise = true), 0.0)
        assertEquals(0.0, ClusterGuidanceCard.exitBearing(180, clockwise = false), 0.0)
    }

    @Test fun `with the fade off, a sharp edge with the rounded corners (#108)`() {
        val sharp = Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888).also { ClusterGuidanceCard.backdrop(it, fade = false) }
        assertEquals(255, Color.alpha(sharp.getPixel(0, 130)))
        assertEquals(255, Color.alpha(sharp.getPixel(130, 0)))
        assertEquals(Color.TRANSPARENT, sharp.getPixel(0, 0))
        assertEquals(255, Color.alpha(sharp.getPixel(130, 130)))
        val faded = Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888).also { ClusterGuidanceCard.backdrop(it) }
        assertTrue(Color.alpha(faded.getPixel(0, 130)) < 16)
    }

    @Test fun `drawn on black that fades out at the edges, hiding the car's own guidance`() {
        val app = RuntimeEnvironment.getApplication()
        val card = ClusterGuidanceCard.render(app, state(route), 260, now = 0L)
        assertEquals(Color.TRANSPARENT, card.getPixel(259, 259))
        assertTrue(Color.alpha(card.getPixel(0, 130)) < 16)
        assertTrue(Color.alpha(card.getPixel(6, 130)) in 1..254)
        assertEquals(255, Color.alpha(card.getPixel(130, 130)))
        assertEquals(Color.BLACK, card.getPixel(130, 240))
        // Over the car's own text, as on the cluster (#108).
        Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply {
                drawColor(0xFF0B0E13.toInt())
                val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 22f; textAlign = android.graphics.Paint.Align.CENTER }
                drawText("Aucune information", 130f, 210f, ink); drawText("de navigation", 130f, 238f, ink)
                drawBitmap(card, 0f, 0f, null)
            }
            File("build/screenshots").mkdirs()
            File("build/screenshots/cluster_guidance_over_car_text.png").outputStream().use { o -> it.compress(Bitmap.CompressFormat.PNG, 100, o) }
        }
        // A preview on a near-black cluster, for the eye.
        val preview = Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888)
        Canvas(preview).apply { drawColor(0xFF0B0E13.toInt()); drawBitmap(card, 0f, 0f, null) }
        File("build/screenshots").mkdirs()
        File("build/screenshots/cluster_guidance.png").outputStream().use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val noStops = ClusterGuidanceCard.render(app, state(null).copy(maneuver = 7, exitNumber = null, action = "Tourner à gauche", road = "Rue Victor Hugo"), 260, now = 0L)
        Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { drawColor(0xFF0B0E13.toInt()); drawBitmap(noStops, 0f, 0f, null) }
            File("build/screenshots/cluster_guidance_nostops.png").outputStream().use { o -> it.compress(Bitmap.CompressFormat.PNG, 100, o) }
        }
        val nothing = ClusterGuidanceCard.render(app, state(null).copy(nextStopMeters = null), 260, now = 0L)
        Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { drawColor(0xFF0B0E13.toInt()); drawBitmap(nothing, 0f, 0f, null) }
            File("build/screenshots/cluster_guidance_nothing.png").outputStream().use { o -> it.compress(Bitmap.CompressFormat.PNG, 100, o) }
        }
        assertTrue(card.width == 260)
    }
}
