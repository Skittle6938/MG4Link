package com.andrerinas.openheadunit.aap

/**
 * The cluster display's declared size for a tile (#77). Android Auto only takes fixed codec sizes;
 * the tile's shape comes from margins: the phone draws in the centred area left inside them, and
 * the decoder crops the margins away when it scales the frame to the tile.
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
        val contentWidth get() = codecWidth - marginWidth
        val contentHeight get() = codecHeight - marginHeight
    }

    /** 1280x720 without margins: what aa-proxy-rs declares, used when no tile size is known. */
    val DEFAULT = Layout(RES_1280x720, 1280, 720, 0, 0)

    fun forTile(tileWidth: Int, tileHeight: Int): Layout {
        if (tileWidth <= 0 || tileHeight <= 0) return DEFAULT
        val small = tileWidth <= 800 && tileHeight <= 480
        val (resolution, w, h) = if (small) Triple(RES_800x480, 800, 480) else Triple(RES_1280x720, 1280, 720)
        // The tile's shape, as large as fits in the codec frame.
        val (contentW, contentH) = if (tileWidth.toLong() * h >= tileHeight.toLong() * w) {
            w to even(w.toLong() * tileHeight / tileWidth)
        } else {
            even(h.toLong() * tileWidth / tileHeight) to h
        }
        return Layout(resolution, w, h, w - contentW.coerceIn(2, w), h - contentH.coerceIn(2, h))
    }

    /**
     * Test (#77): the tile's exact size in the smallest landscape codec frame that holds it, the
     * rest as margins, for the experiments that look for what the phone honours.
     */
    fun exact(tileWidth: Int, tileHeight: Int): Layout {
        if (tileWidth <= 0 || tileHeight <= 0) return DEFAULT
        val (resolution, w, h) = when {
            tileWidth <= 800 && tileHeight <= 480 -> Triple(RES_800x480, 800, 480)
            tileWidth <= 1280 && tileHeight <= 720 -> Triple(RES_1280x720, 1280, 720)
            else -> Triple(RES_1920x1080, 1920, 1080)
        }
        return Layout(resolution, w, h, w - tileWidth.coerceAtMost(w), h - tileHeight.coerceAtMost(h))
    }

    private fun even(value: Long): Int = (value.toInt() / 2) * 2
}
