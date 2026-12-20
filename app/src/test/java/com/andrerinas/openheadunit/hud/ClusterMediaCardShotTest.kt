package com.andrerinas.openheadunit.hud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import org.robolectric.RuntimeEnvironment
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The cluster's media card (#76), with and without a cover, to app/build/screenshots. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [28], qualifiers = "mdpi")
class ClusterMediaCardShotTest {

    private fun cover(): Bitmap {
        val b = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 0f, 400f, 0xFF1A0B2E.toInt(), 0xFFC2306F.toInt(), Shader.TileMode.CLAMP) })
        c.drawCircle(260f, 150f, 100f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 50f, 0f, 250f, 0xFFFFB347.toInt(), 0xFFE8507A.toInt(), Shader.TileMode.CLAMP) })
        return b
    }

    /** The hardest case for the white text: a bright, busy cover. */
    private fun brightCover(): Bitmap {
        val b = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0xFFF4EFE2.toInt())
        val colors = intArrayOf(0xFFFFD23F.toInt(), 0xFFEE6C4D.toInt(), 0xFF98C1D9.toInt(), 0xFFFFFFFF.toInt())
        for (i in 0 until 16) c.drawCircle(50f + i % 4 * 100f, 50f + i / 4 * 100f, 38f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors[(i + i / 4) % 4] })
        return b
    }

    private fun shot(name: String, cover: Bitmap?, song: String = "Midnight Boulevard",
                     album: String = "City Lights", artist: String = "Velvet Avenue", scroll: Int = 0) {
        val card = ClusterMediaCard(RuntimeEnvironment.getApplication(), 260)
        card.bind(song, album, artist, cover, 84_000, 200_000)
        val spec = View.MeasureSpec.makeMeasureSpec(260, View.MeasureSpec.EXACTLY)
        card.view.measure(spec, spec)
        card.view.layout(0, 0, 260, 260)
        if (scroll > 0) texts(card).first { it.text.toString() == song }.scrollX = scroll
        val bitmap = Bitmap.createBitmap(260, 260, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.BLACK); card.view.draw(this) }
        File("build/screenshots").mkdirs()
        File("build/screenshots/$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun texts(card: ClusterMediaCard) = (0 until card.view.childCount)
        .map { card.view.getChildAt(it) }.filterIsInstance<android.widget.TextView>()

    @Test fun longTitle() = shot("cluster_media_card_long", cover(), song = LONG)
    @Test fun longTitleScrolling() = shot("cluster_media_card_scrolling", cover(), song = LONG, scroll = 130)
    @Test fun withoutAlbum() = shot("cluster_media_card_no_album", brightCover(), album = "")

    @Test fun `an album that repeats the title, or none, is left out`() {
        val card = ClusterMediaCard(RuntimeEnvironment.getApplication(), 260)
        fun shown() = texts(card).filter { it.visibility == View.VISIBLE }.map { it.text.toString() }
        card.bind("Song", "Record", "Band", null, 0, 0)
        org.junit.Assert.assertEquals(listOf("♪", "Song", "Record", "Band"), shown())
        for (album in listOf("", "  ", "song ")) {
            card.bind("Song", album, "Band", null, 0, 0)
            org.junit.Assert.assertEquals(listOf("♪", "Song", "Band"), shown())
        }
    }

    private companion object { const val LONG = "Midnight Boulevard (Live at the Harbour)" }

    @Test fun withCover() = shot("cluster_media_card", cover())
    @Test fun withBrightCover() = shot("cluster_media_card_bright", brightCover())
    @Test fun withoutCover() = shot("cluster_media_card_no_cover", null)
}
