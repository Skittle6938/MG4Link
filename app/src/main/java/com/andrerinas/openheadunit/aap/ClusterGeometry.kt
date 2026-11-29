package com.andrerinas.openheadunit.aap

/**
 * The cluster display declared for a tile (#77), so that the phone draws exactly the tile's pixels.
 *
 * Android Auto only takes fixed codec frames; the tile's size comes from margins. The phone reads
 * them in the video configuration's UI config (field 11, `margins` as top, bottom, left, right) and
 * draws in what is left of the frame, at ([Layout.left], [Layout.top]). [ClusterBlit] copies that
 * area into the tile at 1:1.
 *
 * Measured on a phone on 2026-11-29 (Android Auto's own display parameters and a grabbed frame),
 * for every tile size of MG4 Dash: a 587x696 tile in 1280x720 is drawn in Rect(346, 12 - 933, 708).
 * An odd margin gives its extra pixel to the right or the bottom. Without the UI config margins the
 * phone ignores the older margin fields and draws the whole frame; a portrait codec frame makes it
 * drop the connection.
 */
object ClusterGeometry {
    /** VideoCodecResolutionType values. */
    const val RES_800x480 = 1
    const val RES_1280x720 = 2
    const val RES_1920x1080 = 3

    data class Layout(
        val resolution: Int,
        val codecWidth: Int,
        val codecHeight: Int,
        val marginWidth: Int,
        val marginHeight: Int,
    ) {
        /** The area the phone draws in. */
        val contentWidth get() = codecWidth - marginWidth
        val contentHeight get() = codecHeight - marginHeight
        /** The margins on each side, as declared and as the phone places the picture. */
        val left get() = marginWidth / 2
        val right get() = marginWidth - left
        val top get() = marginHeight / 2
        val bottom get() = marginHeight - top
    }

    private class Frame(val resolution: Int, val width: Int, val height: Int)

    /** Landscape frames only, smallest first. */
    private val FRAMES = listOf(
        Frame(RES_800x480, 800, 480),
        Frame(RES_1280x720, 1280, 720),
        Frame(RES_1920x1080, 1920, 1080),
    )

    /** 1280x720 without margins: what aa-proxy-rs declares, used when no tile size is known. */
    val DEFAULT = Layout(RES_1280x720, 1280, 720, 0, 0)

    /**
     * The smallest frame that holds the tile, the rest as margins: the phone then draws the tile's
     * exact size. A tile larger than the largest frame keeps its shape, as large as fits, and is
     * scaled once, uniformly, when it is copied.
     */
    fun forTile(tileWidth: Int, tileHeight: Int): Layout {
        if (tileWidth <= 0 || tileHeight <= 0) return DEFAULT
        val frame = FRAMES.firstOrNull { tileWidth <= it.width && tileHeight <= it.height }
        if (frame != null) {
            return Layout(frame.resolution, frame.width, frame.height, frame.width - tileWidth, frame.height - tileHeight)
        }
        val largest = FRAMES.last()
        val w = largest.width
        val h = largest.height
        val wide = tileWidth.toLong() * h >= tileHeight.toLong() * w
        val contentWidth = if (wide) w else Math.round(h.toDouble() * tileWidth / tileHeight).toInt()
        val contentHeight = if (wide) Math.round(w.toDouble() * tileHeight / tileWidth).toInt() else h
        return Layout(largest.resolution, w, h, w - contentWidth.coerceIn(1, w), h - contentHeight.coerceIn(1, h))
    }
}
