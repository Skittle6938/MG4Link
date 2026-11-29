package com.andrerinas.openheadunit.aap

/**
 * The cluster display's declared size for a tile (#77). Android Auto only takes fixed codec sizes;
 * the tile's shape comes from margins: the phone draws in the centred area left inside them, and
 * [ClusterBlit] copies that area into the tile at 1:1.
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
        /** Width over height of one codec pixel on the tile, x 10000: below 10000 the tile is narrower. */
        val pixelAspectE4: Int = 10000,
    ) {
        val contentWidth get() = codecWidth - marginWidth
        val contentHeight get() = codecHeight - marginHeight
        /** The drawn area is centred: half of each margin on either side. */
        val contentLeft get() = marginWidth / 2
        val contentTop get() = marginHeight / 2
    }

    /** 1280x720 without margins: what aa-proxy-rs declares, used when no tile size is known. */
    val DEFAULT = Layout(RES_1280x720, 1280, 720, 0, 0)

    fun forTile(tileWidth: Int, tileHeight: Int): Layout {
        if (tileWidth <= 0 || tileHeight <= 0) return DEFAULT
        // The phone draws no area taller than wide (a 587x696 tile came back as a wider map with
        // its sides cut), and it drops a portrait codec frame. A tall tile is declared square, its
        // height on each side, with narrower pixels: the phone then draws the map stretched by as
        // much as [ClusterBlit] narrows it back into the tile.
        if (tileHeight > tileWidth) {
            val square = forTile(tileHeight, tileHeight)
            return square.copy(pixelAspectE4 = (10000L * tileWidth / tileHeight).toInt())
        }
        // The smallest codec frame the tile fits in: the phone then draws exactly the tile's
        // pixels, between margins that [ClusterBlit] leaves out.
        val (resolution, w, h) = when {
            tileWidth <= 800 && tileHeight <= 480 -> Triple(RES_800x480, 800, 480)
            tileWidth <= 1280 && tileHeight <= 720 -> Triple(RES_1280x720, 1280, 720)
            else -> Triple(RES_1920x1080, 1920, 1080)
        }
        if (tileWidth <= w && tileHeight <= h) return Layout(resolution, w, h, w - tileWidth, h - tileHeight)
        // Larger than the largest frame: the tile's shape, as large as fits.
        val (contentW, contentH) = if (tileWidth.toLong() * h >= tileHeight.toLong() * w) {
            w to even(w.toLong() * tileHeight / tileWidth)
        } else {
            even(h.toLong() * tileWidth / tileHeight) to h
        }
        return Layout(resolution, w, h, w - contentW.coerceIn(2, w), h - contentH.coerceIn(2, h))
    }

    private fun even(value: Long): Int = (value.toInt() / 2) * 2
}
