/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.airplay

import kotlin.math.roundToInt

/**
 * CarPlay's instrument-cluster screen (stream type 111).
 *
 * The iPhone lists the cluster content it offers in its /info request (`altScreenURLs`); without
 * an initial URL it streams a black frame. The cluster has no input. Apple Maps keeps the car
 * position inside the safe area while the map still fills the panel, so the safe area is set to
 * the part of the panel the cluster leaves uncovered.
 */
object CarPlayClusterDisplay {
    const val MAP_URL = "maps:/car/instrumentcluster/map"

    /**
     * What the dashboard shows: one of the cluster contents the iPhone lists in `altScreenURLs`.
     * On the tested car the turn card needed 0–5 kbit/s against 0.3–4 Mbit/s for the map, and
     * "instrumentcluster" drew the map with the turn card on it.
     */
    enum class Content(val url: String) {
        MAP(MAP_URL),
        TURN_CARD("maps:/car/instrumentcluster/instructioncard"),
        INSTRUMENTS("maps:/car/instrumentcluster"),
    }

    /** Default centre safe-area insets (percent of panel) for instrument-cluster rendering. */
    val SAFE_AREA_PERCENT = AirPlayInsets(top = 16, bottom = 25, left = 35, right = 36)

    /** The driver can move the marker from that centre, in steps of 10 % of the panel. */
    const val MARKER_STEP_PERCENT = 10
    val horizontalSteps = -4..4 // negative = left
    val verticalSteps = -3..3 // negative = up

    /** Where the car marker lands, in percent of the panel (x from the left, y from the top). */
    fun markerPercent(horizontalStep: Int, verticalStep: Int): Pair<Double, Double> {
        val area = SAFE_AREA_PERCENT
        val x = (area.left + 100 - area.right) / 2.0 + horizontalStep.coerceIn(horizontalSteps) * MARKER_STEP_PERCENT
        val y = (area.top + 100 - area.bottom) / 2.0 + verticalStep.coerceIn(verticalSteps) * MARKER_STEP_PERCENT
        return x.coerceIn(MARKER_MARGIN, 100 - MARKER_MARGIN) to y.coerceIn(MARKER_MARGIN, 100 - MARKER_MARGIN)
    }

    private const val MARKER_MARGIN = 5.0

    /**
     * Stream size in percent of the panel. The cluster scales the stream up, so a smaller stream
     * gives a larger map: 83 % is clearly larger and still sharp; 50 % was visibly blurry.
     */
    const val STREAM_SCALE_PERCENT = 83
    val scalePresets = listOf(100, STREAM_SCALE_PERCENT, 67)

    private const val WIDTH_PHYSICAL_MM = 292 // a 12.3-inch 8:3 cluster panel; Apple Maps ignores it here
    private const val FPS = 30

    fun config(
        widthPixels: Int,
        heightPixels: Int,
        scalePercent: Int = STREAM_SCALE_PERCENT,
        horizontalStep: Int = 0,
        verticalStep: Int = 0,
        content: Content = Content.MAP,
    ): AirPlayDisplayConfig {
        // Height rounds to a multiple of 8 and width follows it, so the panel's aspect is kept
        // (83 % of 1920x720 gives exactly 1600x600). The cluster scales the stream to the panel.
        val scale = scalePercent.coerceIn(25, 100)
        val height = roundTo8(heightPixels * scale / 100.0)
        val width = roundTo8(height * widthPixels.toDouble() / heightPixels)
        return AirPlayDisplayConfig(
            widthPixels = width,
            heightPixels = height,
            widthPhysicalMm = WIDTH_PHYSICAL_MM,
            heightPhysicalMm = Math.round(WIDTH_PHYSICAL_MM * height.toDouble() / width).toInt(),
            fps = FPS,
            primaryInputDevice = 0,
            features = 0,
            initialUrl = content.url,
            safeArea = safeArea(width, height, horizontalStep, verticalStep),
            safeAreaDrawOutside = true,
        )
    }

    /**
     * Config for an already-cropped square cluster window (such as MG4's `260×260` clear area
     * right of the dials, rendered at `520×520` 2x). Unlike [config]'s panoramic 8:3 dial insets,
     * only the thin rounded-corner/edge-fade margin is inset so Apple Maps uses the full square.
     */
    fun squareConfig(
        sidePixels: Int,
        safeMarginPixels: Int = SQUARE_SAFE_MARGIN_PX,
        physicalMm: Int = SQUARE_PHYSICAL_MM,
        content: Content = Content.MAP,
    ): AirPlayDisplayConfig {
        val side = roundTo8(sidePixels.toDouble())
        val margin = safeMarginPixels.coerceIn(0, side / 6)
        return AirPlayDisplayConfig(
            widthPixels = side,
            heightPixels = side,
            widthPhysicalMm = physicalMm,
            heightPhysicalMm = physicalMm,
            fps = FPS,
            primaryInputDevice = 0,
            features = 0,
            initialUrl = content.url,
            safeArea = AirPlayInsets(top = margin, bottom = margin, left = margin, right = margin),
            safeAreaDrawOutside = true,
        )
    }

    private const val SQUARE_SAFE_MARGIN_PX = 28
    private const val SQUARE_PHYSICAL_MM = 60

    private const val TILE_DEFAULT_WIDTH = 800
    private const val TILE_DEFAULT_HEIGHT = 480
    private const val TILE_MIN_WIDTH = 240
    private const val TILE_MAX_WIDTH = 1920
    private const val TILE_MIN_HEIGHT = 240
    private const val TILE_MAX_HEIGHT = 1080
    /** MG4 head-unit screen density (~160 dpi ≈ 6.3 px/mm) for crisp Apple Maps labels & turn cards. */
    private const val TILE_PIXELS_PER_MM = 6.3

    /**
     * Config for an external launcher map tile (such as MG4Dash's home-screen map card).
     *
     * Rounds dimensions to multiples of 8 clamped to `240..1920` × `240..1080` (falling back to
     * `800×480` when either dimension is `<= 0`), uses zero safeArea insets so Apple Maps fills
     * the whole tile, and reports realistic physical mm at ~160 dpi.
     */
    fun tileConfig(
        widthPixels: Int,
        heightPixels: Int,
        content: Content = Content.MAP,
    ): AirPlayDisplayConfig {
        val rawWidth = if (widthPixels > 0 && heightPixels > 0) widthPixels else TILE_DEFAULT_WIDTH
        val rawHeight = if (widthPixels > 0 && heightPixels > 0) heightPixels else TILE_DEFAULT_HEIGHT
        val width = roundTo8(rawWidth.coerceIn(TILE_MIN_WIDTH, TILE_MAX_WIDTH).toDouble())
            .coerceIn(TILE_MIN_WIDTH, TILE_MAX_WIDTH)
        val height = roundTo8(rawHeight.coerceIn(TILE_MIN_HEIGHT, TILE_MAX_HEIGHT).toDouble())
            .coerceIn(TILE_MIN_HEIGHT, TILE_MAX_HEIGHT)
        val widthMm = AirPlayDisplaySettings.sanitizeReportedPhysicalMm(
            (width / TILE_PIXELS_PER_MM).roundToInt(),
        )
        val heightMm = AirPlayDisplaySettings.sanitizeReportedPhysicalMm(
            (height / TILE_PIXELS_PER_MM).roundToInt(),
        )
        return AirPlayDisplayConfig(
            widthPixels = width,
            heightPixels = height,
            widthPhysicalMm = widthMm,
            heightPhysicalMm = heightMm,
            fps = FPS,
            primaryInputDevice = 0,
            features = 0,
            initialUrl = content.url,
            safeArea = AirPlayInsets(top = 0, bottom = 0, left = 0, right = 0),
            safeAreaDrawOutside = true,
        )
    }

    // The safe area keeps its measured size around the marker and shrinks only where the marker
    // comes close to a panel edge, so the marker always sits at its centre.
    private fun safeArea(width: Int, height: Int, horizontalStep: Int, verticalStep: Int): AirPlayInsets {
        val area = SAFE_AREA_PERCENT
        val (x, y) = markerPercent(horizontalStep, verticalStep)
        val halfWidth = minOf((100 - area.left - area.right) / 2.0, x, 100 - x)
        val halfHeight = minOf((100 - area.top - area.bottom) / 2.0, y, 100 - y)
        return AirPlayInsets(
            top = (height * (y - halfHeight) / 100).toInt(),
            bottom = (height * (100 - y - halfHeight) / 100).toInt(),
            left = (width * (x - halfWidth) / 100).toInt(),
            right = (width * (100 - x - halfWidth) / 100).toInt(),
        )
    }

    private fun roundTo8(value: Double): Int = (Math.round(value / 8) * 8).toInt().coerceAtLeast(8)
}
