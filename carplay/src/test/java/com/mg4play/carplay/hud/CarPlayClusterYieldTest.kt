package com.mg4play.carplay.hud

import com.mg4play.carplay.hud.CarPlayClusterYield.Page.MEDIA
import com.mg4play.carplay.hud.CarPlayClusterYield.Page.NAVIGATION
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayClusterYieldTest {
    private val both = setOf(MEDIA, NAVIGATION)

    @After
    fun reset() {
        CarPlayClusterYield.clear()
    }

    private fun shown(nowMs: Long): Set<CarPlayClusterYield.Page> =
        both.filterNot { CarPlayClusterYield.active(it, nowMs) }.toSet()

    @Test
    fun request_hidesUntilGivenBackOr60sHoldExpires() {
        assertEquals(both, shown(0L))
        assertTrue(CarPlayClusterYield.request(hidden = true, pages = both, nowMs = 1_000L))
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(1_000L))
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(60_999L))
        assertEquals(both, shown(61_000L))

        // Repeating extends the 60s hold watchdog without flagging a visibility change.
        assertTrue(CarPlayClusterYield.request(hidden = true, pages = both, nowMs = 100_000L))
        assertFalse(CarPlayClusterYield.request(hidden = true, pages = both, nowMs = 150_000L))
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(209_999L))
        assertEquals(both, shown(210_000L))
    }

    @Test
    fun perPageYieldTimersAreIndependent() {
        CarPlayClusterYield.request(hidden = true, pages = setOf(MEDIA), nowMs = 0L)
        assertEquals(setOf(NAVIGATION), shown(0L))

        CarPlayClusterYield.request(hidden = true, pages = setOf(NAVIGATION), nowMs = 30_000L)
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(59_999L))
        assertEquals(setOf(MEDIA), shown(60_000L))
        assertEquals(both, shown(90_000L))
    }

    @Test
    fun onBroadcast_handlesBothAndroidAutoAndCarPlayActionsAndIgnoresOthers() {
        // Unrelated broadcast action is ignored.
        assertFalse(CarPlayClusterYield.onBroadcast("com.example.OTHER", hidden = true, page = null, nowMs = 1_000L))
        assertEquals(both, shown(1_000L))

        // Android Auto yield action (used by MG4Dash, MG4Radio, 360 camera) hides both pages by default.
        assertTrue(
            CarPlayClusterYield.onBroadcast(
                CarPlayClusterYield.ACTION_ANDROID_AUTO,
                hidden = true,
                page = null,
                nowMs = 2_000L,
            ),
        )
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(2_000L))

        // CarPlay yield action can restore one page independently.
        assertTrue(
            CarPlayClusterYield.onBroadcast(
                CarPlayClusterYield.ACTION_CARPLAY,
                hidden = false,
                page = "navigation",
                nowMs = 3_000L,
            ),
        )
        assertEquals(setOf(NAVIGATION), shown(3_000L))

        // CarPlay yield action hides navigation again and Android Auto action restores media.
        assertTrue(
            CarPlayClusterYield.onBroadcast(
                CarPlayClusterYield.ACTION_CARPLAY,
                hidden = true,
                page = "navigation",
                nowMs = 4_000L,
            ),
        )
        assertEquals(emptySet<CarPlayClusterYield.Page>(), shown(4_000L))

        assertTrue(
            CarPlayClusterYield.onBroadcast(
                CarPlayClusterYield.ACTION_ANDROID_AUTO,
                hidden = false,
                page = "media",
                nowMs = 5_000L,
            ),
        )
        assertEquals(setOf(MEDIA), shown(5_000L))

        // Restoring both pages via CarPlay action leaves everything visible.
        assertTrue(
            CarPlayClusterYield.onBroadcast(
                CarPlayClusterYield.ACTION_CARPLAY,
                hidden = false,
                page = null,
                nowMs = 6_000L,
            ),
        )
        assertEquals(both, shown(6_000L))
    }

    @Test
    fun onBroadcast_notifiesListenersImmediatelyOnVisibilityChange() {
        var notifications = 0
        val listener: () -> Unit = { notifications++ }
        CarPlayClusterYield.addListener(listener)
        try {
            assertTrue(
                CarPlayClusterYield.onBroadcast(
                    CarPlayClusterYield.ACTION_CARPLAY,
                    hidden = true,
                    page = "media",
                    nowMs = 1_000L,
                ),
            )
            assertEquals(1, notifications)
            // Repeat hold extension does not change visibility -> no spurious notification.
            assertFalse(
                CarPlayClusterYield.onBroadcast(
                    CarPlayClusterYield.ACTION_CARPLAY,
                    hidden = true,
                    page = "media",
                    nowMs = 10_000L,
                ),
            )
            assertEquals(1, notifications)
            assertTrue(
                CarPlayClusterYield.onBroadcast(
                    CarPlayClusterYield.ACTION_ANDROID_AUTO,
                    hidden = false,
                    page = "media",
                    nowMs = 12_000L,
                ),
            )
            assertEquals(2, notifications)
        } finally {
            CarPlayClusterYield.removeListener(listener)
        }
    }

    @Test
    fun squareConfig_usesSquareSafeAreaAndPhysicalSize() {
        val cfg = com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay.squareConfig(
            sidePixels = CarPlayClusterPolicy.CLUSTER_MAP_WIDTH,
        )
        assertEquals(520, cfg.widthPixels)
        assertEquals(520, cfg.heightPixels)
        assertEquals(60, cfg.widthPhysicalMm)
        assertEquals(60, cfg.heightPhysicalMm)
        val safe = cfg.safeArea!!
        assertEquals(28, safe.left)
        assertEquals(28, safe.right)
        assertEquals(28, safe.top)
        assertEquals(28, safe.bottom)
        // Usable width is 464 px (not 151 px from panoramic 8:3 dial insets).
        assertEquals(464, cfg.widthPixels - safe.left - safe.right)
    }
}
