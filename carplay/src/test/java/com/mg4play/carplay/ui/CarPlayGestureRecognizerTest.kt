package com.mg4play.carplay.ui

import com.mg4play.carplay.ui.CarPlayGestureRecognizer.Action
import com.mg4play.carplay.ui.CarPlayGestureRecognizer.Env
import com.mg4play.carplay.ui.CarPlayGestureRecognizer.Kind
import com.mg4play.carplay.ui.CarPlayGestureRecognizer.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [CarPlayGestureRecognizer] covering all 6 MG4Link-equivalent gestures
 * across both fullscreen (`windowTop = 0`) and car-bar (`windowTop = 80`) layouts.
 */
class CarPlayGestureRecognizerTest {

    private val width = 1920
    private val withDash = Env(usableWidth = width, density = 1f, mg4DashStrip = true, topGestures = true)
    private val withoutDash = withDash.copy(mg4DashStrip = false)
    private val carKeepsTop = withDash.copy(topGestures = false)

    private class Harness(var env: Env, val windowTop: Float = 0f) {
        val recognizer = CarPlayGestureRecognizer()
        val events = ArrayList<CarPlayGestureRecognizer.Event>()
        val kinds: List<Kind> get() = events.map { it.kind }
        var consumedAny = false

        fun send(action: Action, count: Int, x0: Float, y0: Float, y1: Float = Float.NaN) {
            val result = recognizer.onTouch(
                Sample(
                    action = action,
                    pointerCount = count,
                    x0 = x0,
                    y0 = y0,
                    y1 = y1,
                    rawX = x0,
                    rawY = y0 + windowTop,
                ),
                env,
            )
            events += result.events
            if (result.consumed) consumedAny = true
        }
    }

    // ── 1. 1-finger swipe down from top edge: MG4Dash shortcuts menu ─────────

    @Test
    fun oneFingerTopPullRelaysBeginMoveEndToMg4Dash() {
        val h = Harness(withDash)
        h.send(Action.DOWN, 1, 500f, 5f)
        h.send(Action.MOVE, 1, 500f, 20f)
        assertTrue(h.kinds.isEmpty())
        h.send(Action.MOVE, 1, 500f, 60f)
        h.send(Action.MOVE, 1, 500f, 140f)
        h.send(Action.UP, 1, 500f, 140f)

        assertEquals(listOf(Kind.MENU_PULL_BEGIN, Kind.MENU_PULL_MOVE, Kind.MENU_PULL_END), h.kinds)
        assertEquals(55f, h.events[0].dy, 0.01f)
        assertEquals(135f, h.events[1].dy, 0.01f)
        assertEquals(135f, h.events[2].dy, 0.01f)
        assertTrue(h.consumedAny)
    }

    @Test
    fun oneFingerTopPullUsesWider60pxBandBelowCarStatusBar() {
        val h = Harness(withDash, windowTop = 80f)
        h.send(Action.DOWN, 1, 500f, 55f)
        h.send(Action.MOVE, 1, 500f, 150f)
        assertEquals(listOf(Kind.MENU_PULL_BEGIN), h.kinds)
        assertTrue(h.consumedAny)
    }

    @Test
    fun oneFingerTopPullRejectsOutsideBandFullscreenAndBelowBar() {
        val full = Harness(withDash, windowTop = 0f)
        full.send(Action.DOWN, 1, 500f, 25f)
        full.send(Action.MOVE, 1, 500f, 200f)
        assertTrue(full.kinds.isEmpty())
        assertFalse(full.consumedAny)

        val belowBar = Harness(withDash, windowTop = 80f)
        belowBar.send(Action.DOWN, 1, 500f, 65f)
        belowBar.send(Action.MOVE, 1, 500f, 220f)
        assertTrue(belowBar.kinds.isEmpty())
        assertFalse(belowBar.consumedAny)
    }

    @Test
    fun oneFingerTopPullCancelsWhenSecondFingerJoins() {
        val h = Harness(withDash)
        h.send(Action.DOWN, 1, 500f, 5f)
        h.send(Action.MOVE, 1, 500f, 100f)
        h.send(Action.POINTER_DOWN, 2, 500f, 100f, y1 = 90f)
        assertEquals(listOf(Kind.MENU_PULL_BEGIN, Kind.MENU_PULL_CANCEL), h.kinds)
    }

    @Test
    fun oneFingerTopPullSuppressedWhenTopGesturesFalseOrStripOff() {
        for (env in listOf(carKeepsTop, withoutDash)) {
            val h = Harness(env)
            h.send(Action.DOWN, 1, 500f, 5f)
            h.send(Action.MOVE, 1, 500f, 150f)
            h.send(Action.UP, 1, 500f, 150f)
            assertTrue(h.kinds.isEmpty())
            assertFalse(h.consumedAny)
        }
    }

    // ── 2. 2-finger swipe down from top edge: HOME ───────────────────────────

    @Test
    fun twoFingersFromTopTriggerHomeInFullscreenAndBelowBar() {
        for (windowTop in listOf(0f, 80f)) {
            val h = Harness(withDash, windowTop = windowTop)
            h.send(Action.DOWN, 1, 500f, 20f)
            h.send(Action.POINTER_DOWN, 2, 500f, 20f, y1 = 30f)
            h.send(Action.MOVE, 2, 500f, 150f, y1 = 160f)
            assertTrue(h.kinds.isEmpty())
            h.send(Action.MOVE, 2, 505f, 250f, y1 = 260f)
            assertEquals(listOf(Kind.HOME), h.kinds)
            assertTrue(h.consumedAny)
        }
    }

    @Test
    fun twoFingersFromTopSuppressedWhenTopGesturesFalse() {
        val h = Harness(carKeepsTop)
        h.send(Action.DOWN, 1, 500f, 30f)
        h.send(Action.POINTER_DOWN, 2, 500f, 30f, y1 = 40f)
        h.send(Action.MOVE, 2, 500f, 300f, y1 = 310f)
        assertTrue(h.kinds.isEmpty())
        assertFalse(h.consumedAny)
    }

    // ── 3. 1-finger inward from left or right edge: SIDE_HOME ────────────────

    @Test
    fun oneFingerInwardFromLeftAndRightEdgesTriggersSideHome() {
        val swipes = listOf(
            Triple(12f, 140f, 410f),
            Triple(12f, 140f, 520f),
            Triple(1908f, 1780f, 410f),
            Triple(1908f, 1780f, 280f),
        )
        for ((startX, endX, endY) in swipes) {
            val h = Harness(carKeepsTop)
            h.send(Action.DOWN, 1, startX, 400f)
            h.send(Action.MOVE, 1, endX, endY)
            assertTrue(h.kinds.isEmpty())
            assertFalse(h.consumedAny)
            h.send(Action.UP, 1, endX, endY)
            assertEquals(listOf(Kind.SIDE_HOME), h.kinds)
            assertTrue(h.consumedAny)
        }
    }

    @Test
    fun sideHomeRespectsDisplayDensity() {
        val hdpi = Env(usableWidth = width, density = 2f, mg4DashStrip = true, topGestures = true)
        val tooShort = Harness(hdpi)
        tooShort.send(Action.DOWN, 1, 20f, 400f)
        tooShort.send(Action.MOVE, 1, 150f, 400f)
        tooShort.send(Action.UP, 1, 150f, 400f)
        assertTrue(tooShort.kinds.isEmpty())

        val enough = Harness(hdpi)
        enough.send(Action.DOWN, 1, 20f, 400f)
        enough.send(Action.MOVE, 1, 220f, 410f)
        enough.send(Action.UP, 1, 220f, 410f)
        assertEquals(listOf(Kind.SIDE_HOME), enough.kinds)
    }

    // ── 4. 2-finger swipe right from left edge: EXIT_DIALOG ──────────────────

    @Test
    fun twoFingersRightFromLeftEdgeOpensExitDialog() {
        val h = Harness(carKeepsTop)
        h.send(Action.DOWN, 1, 40f, 400f)
        h.send(Action.POINTER_DOWN, 2, 40f, 400f, y1 = 420f)
        h.send(Action.MOVE, 2, 300f, 410f, y1 = 430f)
        assertEquals(listOf(Kind.EXIT_DIALOG), h.kinds)
        assertTrue(h.consumedAny)
    }

    // ── 5. 2-finger swipe left from right edge: TOGGLE_FULLSCREEN ────────────

    @Test
    fun twoFingersLeftFromRightEdgeTogglesFullscreenAndCancelsSideHome() {
        val h = Harness(carKeepsTop)
        h.send(Action.DOWN, 1, 1910f, 400f)
        h.send(Action.POINTER_DOWN, 2, 1910f, 400f, y1 = 420f)
        h.send(Action.MOVE, 2, 1650f, 410f, y1 = 430f)
        h.send(Action.POINTER_UP, 2, 1650f, 410f, y1 = 430f)
        h.send(Action.UP, 1, 1650f, 410f)
        assertEquals(listOf(Kind.TOGGLE_FULLSCREEN), h.kinds)
        assertTrue(h.consumedAny)
    }

    // ── 6. 3-finger swipe down anywhere: DISCONNECT ──────────────────────────

    @Test
    fun threeFingersDownAnywhereTriggersDisconnect() {
        val h = Harness(carKeepsTop)
        h.send(Action.DOWN, 1, 900f, 300f)
        h.send(Action.POINTER_DOWN, 2, 900f, 300f, y1 = 310f)
        h.send(Action.POINTER_DOWN, 3, 900f, 300f, y1 = 310f)
        h.send(Action.MOVE, 3, 910f, 560f, y1 = 570f)
        assertEquals(listOf(Kind.DISCONNECT), h.kinds)
        assertTrue(h.consumedAny)
    }

    @Test
    fun threeFingersSidewaysDoNotDisconnect() {
        val h = Harness(withDash)
        h.send(Action.DOWN, 1, 900f, 300f)
        h.send(Action.POINTER_DOWN, 2, 900f, 300f, y1 = 310f)
        h.send(Action.POINTER_DOWN, 3, 900f, 300f, y1 = 310f)
        h.send(Action.MOVE, 3, 1200f, 560f, y1 = 570f)
        assertTrue(h.kinds.isEmpty())
        assertFalse(h.consumedAny)
    }

    // ── Normal CarPlay touches pass through unconsumed ───────────────────────

    @Test
    fun normalCarPlayTapDragAndCenterTwoFingerPinchPassThroughUnconsumed() {
        val tap = Harness(withDash)
        tap.send(Action.DOWN, 1, 900f, 400f)
        tap.send(Action.MOVE, 1, 960f, 300f)
        tap.send(Action.UP, 1, 960f, 300f)
        assertTrue(tap.kinds.isEmpty())
        assertFalse(tap.consumedAny)

        val pinch = Harness(withDash)
        pinch.send(Action.DOWN, 1, 700f, 320f)
        pinch.send(Action.POINTER_DOWN, 2, 700f, 320f, y1 = 380f)
        pinch.send(Action.MOVE, 2, 620f, 480f, y1 = 540f)
        pinch.send(Action.POINTER_UP, 2, 620f, 480f, y1 = 540f)
        pinch.send(Action.UP, 1, 620f, 480f)
        assertTrue(pinch.kinds.isEmpty())
        assertFalse(pinch.consumedAny)
    }

    // ── MG4Dash bridge contract constants pinned ─────────────────────────────

    @Test
    fun mg4DashBridgeContractConstantsMatchMg4Dash() {
        assertEquals("app.mg4dash", CarPlayGestureRecognizer.Mg4DashBridgeContract.MG4DASH_PACKAGE)
        assertEquals("mg4dash_shortcuts_strip", CarPlayGestureRecognizer.Mg4DashBridgeContract.GLOBAL_SHORTCUTS_STRIP)
        assertEquals("app.mg4dash.SHORTCUTS_PULL", CarPlayGestureRecognizer.Mg4DashBridgeContract.ACTION_SHORTCUTS_PULL)
        assertEquals("app.mg4dash.LINK_IMMERSIVE", CarPlayGestureRecognizer.Mg4DashBridgeContract.ACTION_LINK_IMMERSIVE)
        assertEquals("app.mg4dash.CARPLAY_IMMERSIVE", CarPlayGestureRecognizer.Mg4DashBridgeContract.ACTION_CARPLAY_IMMERSIVE)
        assertEquals("mg4play_car_pulldown", CarPlayGestureRecognizer.Mg4DashBridgeContract.GLOBAL_CARPLAY_CAR_PULLDOWN)
    }
}
