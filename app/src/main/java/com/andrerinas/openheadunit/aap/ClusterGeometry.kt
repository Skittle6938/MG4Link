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
        /** The tile's own size, copied 1:1 out of the drawn area; 0 when it is the whole area. */
        val tileWidth: Int = 0,
        val tileHeight: Int = 0,
    ) {
        val contentWidth get() = codecWidth - marginWidth
        val contentHeight get() = codecHeight - marginHeight
        /** The drawn area is centred: half of each margin on either side. */
        val contentLeft get() = marginWidth / 2
        val contentTop get() = marginHeight / 2
        /** What goes to the tile: its exact size, at most one pixel less than the drawn area. */
        val cropWidth get() = if (tileWidth in 1..contentWidth) tileWidth else contentWidth
        val cropHeight get() = if (tileHeight in 1..contentHeight) tileHeight else contentHeight
    }

    /** 1280x720 without margins: what aa-proxy-rs declares, used when no tile size is known. */
    val DEFAULT = Layout(RES_1280x720, 1280, 720, 0, 0)

    fun forTile(tileWidth: Int, tileHeight: Int): Layout {
        if (tileWidth <= 0 || tileHeight <= 0) return DEFAULT
        // As beta11: the tile's shape, as large as fits in the codec frame, with even margins;
        // [ClusterBlit] scales that area into the tile.
        val small = tileWidth <= 800 && tileHeight <= 480
        val (resolution, w, h) = if (small) Triple(RES_800x480, 800, 480) else Triple(RES_1280x720, 1280, 720)
        val (contentW, contentH) = if (tileWidth.toLong() * h >= tileHeight.toLong() * w) {
            w to even(w.toLong() * tileHeight / tileWidth)
        } else {
            even(h.toLong() * tileWidth / tileHeight) to h
        }
        return Layout(resolution, w, h, w - contentW.coerceIn(2, w), h - contentH.coerceIn(2, h))
    }

    private fun even(value: Long): Int = (value.toInt() / 2) * 2
}
