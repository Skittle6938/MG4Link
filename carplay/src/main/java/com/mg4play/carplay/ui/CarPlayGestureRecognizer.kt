package com.mg4play.carplay.ui

import kotlin.math.abs

/**
 * Pure-JVM touch gesture recognizer for MG4Play, ported cleanly from MG4Link's
 * `TopGestureRecognizer` so CarPlay on the MG4 shares the exact same multi-touch gestures:
 *
 * - 1 finger down from the top edge (`<= 20px`, or `<= 60px` below the car status bar):
 *   MG4Dash shortcuts pull (`MENU_PULL_BEGIN`, `MENU_PULL_MOVE`, `MENU_PULL_END`, `MENU_PULL_CANCEL`)
 *   when MG4Dash's strip is active and the car's pull-down is off.
 * - 2 fingers down from the top edge: return to the car launcher (`HOME`) when top gestures are enabled.
 * - 1 finger inward from the left or right edge: return to the car launcher (`SIDE_HOME`).
 * - 2 fingers right from the left edge: open the quick exit/settings menu (`EXIT_DIALOG`).
 * - 2 fingers left from the right edge: toggle full screen (`TOGGLE_FULLSCREEN`).
 * - 3 fingers down anywhere: disconnect CarPlay (`DISCONNECT`).
 *
 * Coordinates are window-relative except [Sample.rawX] / [Sample.rawY] (screen coordinates):
 * when the car status bar sits above the window (`NAV_ONLY`), `rawY - y0` gives the bar height.
 */
class CarPlayGestureRecognizer {

    enum class Action { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL, OTHER }

    enum class Kind {
        MENU_PULL_BEGIN,
        MENU_PULL_MOVE,
        MENU_PULL_END,
        MENU_PULL_CANCEL,
        HOME,
        SIDE_HOME,
        DISCONNECT,
        EXIT_DIALOG,
        TOGGLE_FULLSCREEN,
    }

    data class Event(val kind: Kind, val dy: Float = 0f)

    /** One touch sample: primary pointer (and second pointer Y), in window and screen coordinates. */
    data class Sample(
        val action: Action,
        val pointerCount: Int,
        val x0: Float,
        val y0: Float,
        val y1: Float,
        val rawX: Float,
        val rawY: Float,
    )

    /**
     * @param usableWidth width of the projection window, used for the right-edge band.
     * @param density display density, used for dp-based swipe thresholds.
     * @param mg4DashStrip true when MG4Dash is installed and its top shortcuts strip is enabled.
     * @param topGestures true when MG4Play owns the top edge (false when car pull-down over CarPlay is on).
     */
    data class Env(
        val usableWidth: Int,
        val density: Float,
        val mg4DashStrip: Boolean,
        val topGestures: Boolean,
    )

    data class Result(val consumed: Boolean, val events: List<Event>)

    private var menuCandidate = false
    private var menuPulling = false
    private var menuDownX = 0f
    private var menuDownY = 0f

    private var homeSwipeDirection = 0
    private var homeDownX = 0f
    private var homeDownY = 0f

    private var edgeX = 0f
    private var edgeY = 0f
    private var potentialEdge = false
    private var potentialTop = false

    private var threeX = 0f
    private var threeY = 0f
    private var potentialThree = false

    fun onTouch(s: Sample, env: Env): Result {
        val events = ArrayList<Event>(1)
        if (menu(s, env, events)) return Result(true, events)
        if (sideHome(s, env)) return Result(true, listOf(Event(Kind.SIDE_HOME)))
        val consumed = gestures(s, env, events)
        return Result(consumed, events)
    }

    /** Clears any in-flight gesture tracking (e.g. on pause or overlay transition). */
    fun reset() {
        menuCandidate = false
        menuPulling = false
        menuDownX = 0f
        menuDownY = 0f
        homeSwipeDirection = 0
        homeDownX = 0f
        homeDownY = 0f
        edgeX = 0f
        edgeY = 0f
        potentialEdge = false
        potentialTop = false
        threeX = 0f
        threeY = 0f
        potentialThree = false
    }

    private fun sideHome(s: Sample, env: Env): Boolean {
        when (s.action) {
            Action.DOWN -> {
                homeDownX = s.x0
                homeDownY = s.y0
                val band = HOME_EDGE_DP * env.density
                homeSwipeDirection = when {
                    s.x0 !in 0f..<env.usableWidth.toFloat() -> 0
                    s.x0 < band -> 1
                    s.x0 >= env.usableWidth - band -> -1
                    else -> 0
                }
            }
            Action.POINTER_DOWN, Action.CANCEL -> homeSwipeDirection = 0
            Action.UP -> {
                // Wait for release so a second finger can claim the two-finger edge gestures.
                val inward = (s.x0 - homeDownX) * homeSwipeDirection
                homeSwipeDirection = 0
                return inward >= HOME_DISTANCE_DP * env.density && abs(s.y0 - homeDownY) <= inward
            }
            else -> {}
        }
        return false
    }

    /** One finger from the top band, clearly moving down: take ownership and relay to MG4Dash. */
    private fun menu(s: Sample, env: Env, out: MutableList<Event>): Boolean {
        when (s.action) {
            Action.DOWN -> {
                menuPulling = false
                menuDownX = s.rawX
                menuDownY = s.rawY
                menuCandidate = s.y0 <= edgePx(s) && env.mg4DashStrip && env.topGestures
            }
            Action.POINTER_DOWN -> {
                if (menuPulling) {
                    out += Event(Kind.MENU_PULL_CANCEL)
                    menuPulling = false
                }
                menuCandidate = false
            }
            Action.MOVE -> {
                val dy = s.rawY - menuDownY
                if (menuPulling) {
                    out += Event(Kind.MENU_PULL_MOVE, dy)
                    return true
                }
                val dx = s.rawX - menuDownX
                if (menuCandidate && s.pointerCount == 1 && dy > MENU_PULL_DP * env.density && abs(dx) < dy * 0.5f) {
                    menuPulling = true
                    menuCandidate = false
                    out += Event(Kind.MENU_PULL_BEGIN, dy)
                    return true
                }
            }
            Action.UP, Action.CANCEL -> {
                menuCandidate = false
                if (menuPulling) {
                    menuPulling = false
                    out += Event(Kind.MENU_PULL_END, s.rawY - menuDownY)
                    return true
                }
            }
            else -> {}
        }
        return menuPulling
    }

    /**
     * Top-band height in window pixels: 20 px when fullscreen from screen y=0, or 60 px when the
     * window sits below the car's status bar (windowTop > 1 px) so a finger sliding out of the
     * car bar still triggers the MG4Dash shortcuts pull.
     */
    private fun edgePx(s: Sample): Float {
        val windowTop = s.rawY - s.y0
        return if (windowTop > 1f) MENU_PULL_EDGE_BELOW_BAR_PX else MENU_PULL_EDGE_PX
    }

    private fun gestures(s: Sample, env: Env, out: MutableList<Event>): Boolean {
        if (s.pointerCount == 2) {
            potentialThree = false
            when (s.action) {
                Action.POINTER_DOWN -> {
                    edgeX = s.x0
                    edgeY = s.y0
                    potentialEdge = edgeX < EDGE_PX || edgeX > env.usableWidth - EDGE_PX
                    potentialTop = env.topGestures && edgeY < TOP_PX && s.y1 < TOP_PX
                }
                Action.MOVE -> {
                    if (potentialTop && s.y0 - edgeY > SWIPE_PX && abs(s.x0 - edgeX) < TOP_SIDE_PX) {
                        potentialTop = false
                        potentialEdge = false
                        out += Event(Kind.HOME)
                        return true
                    }
                    if (potentialEdge) {
                        val deltaX = s.x0 - edgeX
                        val deltaY = abs(s.y0 - edgeY)
                        if (deltaX > SWIPE_PX && deltaY < EDGE_SIDE_PX) {
                            potentialEdge = false
                            out += Event(Kind.EXIT_DIALOG)
                            return true
                        }
                        if (deltaX < -SWIPE_PX && deltaY < EDGE_SIDE_PX) {
                            potentialEdge = false
                            out += Event(Kind.TOGGLE_FULLSCREEN)
                            return true
                        }
                    }
                }
                else -> {}
            }
        }

        if (s.pointerCount >= 3) {
            potentialEdge = false
            potentialTop = false
            when (s.action) {
                Action.POINTER_DOWN -> if (s.pointerCount == 3) {
                    threeX = s.x0
                    threeY = s.y0
                    potentialThree = true
                }
                Action.MOVE -> if (potentialThree) {
                    val deltaY = s.y0 - threeY
                    val deltaX = abs(s.x0 - threeX)
                    if (deltaY > SWIPE_PX && deltaX < THREE_SIDE_PX) {
                        potentialThree = false
                        out += Event(Kind.DISCONNECT)
                        return true
                    }
                }
                Action.UP, Action.CANCEL -> potentialThree = false
                else -> {}
            }
        } else if (s.pointerCount < 3) {
            when (s.action) {
                Action.UP, Action.CANCEL, Action.POINTER_UP -> potentialThree = false
                else -> {}
            }
        }
        return false
    }

    /** Exact MG4Dash broadcast & Global-setting contract shared with MG4Link, plus gesture thresholds. */
    companion object Mg4DashBridgeContract {
        const val MG4DASH_PACKAGE = "app.mg4dash"
        const val GLOBAL_SHORTCUTS_STRIP = "mg4dash_shortcuts_strip"
        const val GLOBAL_CARPLAY_CAR_PULLDOWN = "mg4play_car_pulldown"
        const val ACTION_SHORTCUTS_PULL = "app.mg4dash.SHORTCUTS_PULL"
        const val ACTION_LINK_IMMERSIVE = "app.mg4dash.LINK_IMMERSIVE"
        const val ACTION_CARPLAY_IMMERSIVE = "app.mg4dash.CARPLAY_IMMERSIVE"
        const val EXTRA_PULL_PHASE = "phase"
        const val EXTRA_PULL_DY = "dy"
        const val EXTRA_IMMERSIVE = "immersive"

        const val MENU_PULL_EDGE_PX = 20f
        const val MENU_PULL_EDGE_BELOW_BAR_PX = 60f
        const val MENU_PULL_DP = 40
        const val HOME_EDGE_DP = 28
        const val HOME_DISTANCE_DP = 96
        const val EDGE_PX = 100
        const val TOP_PX = 100
        const val SWIPE_PX = 200
        const val TOP_SIDE_PX = 100
        const val EDGE_SIDE_PX = 100
        const val THREE_SIDE_PX = 150
    }
}
