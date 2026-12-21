package com.andrerinas.openheadunit.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView

/**
 * The playing track as a card for the instrument cluster (#76), in the style of MG4 Dash's media
 * widget: the cover fills the card, darkened only behind the title, the album, the artist and a thin
 * progress line at the bottom. A title too long for the card scrolls twice, then stays still. No buttons: the cluster is not touched.
 *
 * Sizes are cluster pixels, scaled from the 260 px design, so the card does not depend on the
 * cluster display's density.
 */
internal class ClusterMediaCard(context: Context, side: Int) {
    private val scale = side / 260f
    private fun px(v: Float) = Math.round(v * scale)

    val view = FrameLayout(context)
    private val art = ImageView(context)
    private val placeholder = TextView(context)
    private val title = TextView(context)
    private val album = TextView(context)
    private val artist = TextView(context)
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private var boundCover: Bitmap? = null
    private var coverBound = false

    init {
        val radius = px(14f).toFloat()
        view.setBackgroundColor(BACKGROUND)
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) = outline.setRoundRect(0, 0, v.width, v.height, radius)
        }

        art.scaleType = ImageView.ScaleType.CENTER_CROP
        view.addView(art, FrameLayout.LayoutParams(side, side))

        placeholder.text = "♪"
        placeholder.gravity = Gravity.CENTER
        placeholder.setTextColor(ACCENT)
        placeholder.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(90f).toFloat())
        view.addView(placeholder, FrameLayout.LayoutParams(side, px(190f)))

        // Darker only behind the text, so it stays readable on any cover and the artwork shows.
        val shade = View(context)
        shade.background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0xE6060A10.toInt(), 0xB3060A10.toInt(), 0x00060A10))
        view.addView(shade, FrameLayout.LayoutParams(side, px(150f), Gravity.BOTTOM))

        fun line(text: TextView, size: Float, color: Int, bottom: Float, bold: Boolean) {
            text.setTextColor(color)
            text.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size).toFloat())
            text.isSingleLine = true
            text.ellipsize = TextUtils.TruncateAt.END
            if (bold) text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            view.addView(text, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM).also { it.leftMargin = px(16f); it.rightMargin = px(16f); it.bottomMargin = px(bottom) })
        }
        line(title, 20f, Color.WHITE, TITLE_BOTTOM, bold = true)
        title.ellipsize = TextUtils.TruncateAt.MARQUEE
        title.marqueeRepeatLimit = 2
        title.isSelected = true // scrolls without the focus, which this window never has
        line(album, 15f, 0xFFE6E6EA.toInt(), 46f, bold = false)
        line(artist, 15f, 0xFFE6E6EA.toInt(), 26f, bold = false)

        progress.max = 1000
        progress.progressDrawable = LayerDrawable(arrayOf(
            ColorDrawable(0x40FFFFFF),
            ClipDrawable(ColorDrawable(ACCENT), Gravity.START, ClipDrawable.HORIZONTAL),
        )).also { it.setId(0, android.R.id.background); it.setId(1, android.R.id.progress) }
        view.addView(progress, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, maxOf(2, px(3f)), Gravity.BOTTOM).also {
            it.leftMargin = px(16f); it.rightMargin = px(16f); it.bottomMargin = px(16f)
        })
    }

    /** [from] is the album, left out when the phone gives none or when it only repeats the title. */
    fun bind(song: String, from: String, by: String, cover: Bitmap?, positionMs: Long, durationMs: Long) {
        val record = from.takeIf { it.isNotBlank() && !it.trim().equals(song.trim(), ignoreCase = true) }.orEmpty()
        if (album.text.toString() != record) album.text = record
        album.visibility = if (record.isEmpty()) View.GONE else View.VISIBLE
        val bottom = px(if (record.isEmpty()) TITLE_BOTTOM else TITLE_BOTTOM + 20f)
        (title.layoutParams as FrameLayout.LayoutParams).let {
            if (it.bottomMargin != bottom) { it.bottomMargin = bottom; title.layoutParams = it }
        }
        if (title.text != song) title.text = song
        if (artist.text != by) artist.text = by
        if (!coverBound || boundCover !== cover) {
            boundCover = cover
            coverBound = true
            art.setImageBitmap(cover)
        }
        placeholder.visibility = if (cover == null) View.VISIBLE else View.GONE
        progress.visibility = if (durationMs > 0) View.VISIBLE else View.INVISIBLE
        if (durationMs > 0) progress.progress = (positionMs * 1000 / durationMs).toInt().coerceIn(0, 1000)
    }

    companion object {
        /** The title above the artist alone; the album takes one line more. */
        private const val TITLE_BOTTOM = 46f
        /** The approved design's colours: MG4 Dash's default accent and card background. */
        const val ACCENT = 0xFF00D2FF.toInt()
        const val BACKGROUND = 0xFF06252C.toInt()
    }
}
