package com.mg4play.carplay.hud

import android.graphics.SurfaceTexture
import android.view.Surface
import com.mg4play.carplay.hud.CarPlayClusterStreamRouter.BlitHandle
import com.mg4play.carplay.hud.CarPlayClusterStreamRouter.OutputOwner
import com.mg4play.carplay.hud.CarPlayProjectionTilePolicy.Source
import com.mg4play.carplay.protocol.airplay.AirPlayInsets
import com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay
import com.mg4play.carplay.settings.Mg4PlaySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class CarPlayProjectionTilePolicyTest {

    @Test
    fun source_routesToTileOnlyWhenEnabledTargetedDeclaredAndStreamActive() {
        assertEquals(
            Source.MAP,
            CarPlayProjectionTilePolicy.source(
                extraMapEnabled = true,
                forTile = true,
                declaredForTile = true,
                streamActive = true,
            ),
        )
        assertEquals(
            Source.NONE,
            CarPlayProjectionTilePolicy.source(
                extraMapEnabled = false,
                forTile = true,
                declaredForTile = true,
                streamActive = true,
            ),
        )
        assertEquals(
            Source.NONE,
            CarPlayProjectionTilePolicy.source(
                extraMapEnabled = true,
                forTile = false,
                declaredForTile = true,
                streamActive = true,
            ),
        )
        assertEquals(
            Source.NONE,
            CarPlayProjectionTilePolicy.source(
                extraMapEnabled = true,
                forTile = true,
                declaredForTile = false,
                streamActive = true,
            ),
        )
        assertEquals(
            Source.NONE,
            CarPlayProjectionTilePolicy.source(
                extraMapEnabled = true,
                forTile = true,
                declaredForTile = true,
                streamActive = false,
            ),
        )
    }

    @Test
    fun reason_matchesFrozenWireContractAnd8sNoMapThreshold() {
        assertEquals(0, CarPlayProjectionTileService.REASON_NONE)
        assertEquals(1, CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER)
        assertEquals(2, CarPlayProjectionTileService.REASON_MAP_OFF)
        assertEquals(3, CarPlayProjectionTileService.REASON_NO_MAP)
        assertEquals(8_000L, CarPlayProjectionTilePolicy.MAP_WAIT_MS)

        // Extra map off wins regardless of session state.
        assertEquals(
            CarPlayProjectionTileService.REASON_MAP_OFF,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = false,
                forTile = true,
                mapRunningForTile = false,
                ranThisSession = false,
                declaredForTile = true,
                declaredAgoMs = 20_000L,
            ),
        )
        // Extra map on but targeted at cluster wins regardless of session state.
        assertEquals(
            CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = false,
                mapRunningForTile = false,
                ranThisSession = false,
                declaredForTile = false,
                declaredAgoMs = null,
            ),
        )
        // Targeted at tile, no session -> NONE.
        assertEquals(
            CarPlayProjectionTileService.REASON_NONE,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = true,
                mapRunningForTile = false,
                ranThisSession = false,
                declaredForTile = false,
                declaredAgoMs = null,
            ),
        )
        // Declared for tile, waiting < 8,000 ms -> NONE.
        assertEquals(
            CarPlayProjectionTileService.REASON_NONE,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = true,
                mapRunningForTile = false,
                ranThisSession = false,
                declaredForTile = true,
                declaredAgoMs = 7_999L,
            ),
        )
        // Declared for tile, >= 8,000 ms with no picture -> NO_MAP.
        assertEquals(
            CarPlayProjectionTileService.REASON_NO_MAP,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = true,
                mapRunningForTile = false,
                ranThisSession = false,
                declaredForTile = true,
                declaredAgoMs = 8_000L,
            ),
        )
        // Already rendered a picture this session -> NONE even after 8,000 ms.
        assertEquals(
            CarPlayProjectionTileService.REASON_NONE,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = true,
                mapRunningForTile = false,
                ranThisSession = true,
                declaredForTile = true,
                declaredAgoMs = 30_000L,
            ),
        )
        // Currently showing -> NONE.
        assertEquals(
            CarPlayProjectionTileService.REASON_NONE,
            CarPlayProjectionTilePolicy.reason(
                extraMapEnabled = true,
                forTile = true,
                mapRunningForTile = true,
                ranThisSession = true,
                declaredForTile = true,
                declaredAgoMs = 30_000L,
            ),
        )
    }

    @Test
    fun mayDetach_enforcesHolderUidIsolation() {
        assertTrue(CarPlayProjectionTilePolicy.mayDetach(callerUid = 10_042, holderUid = 10_042))
        assertFalse(CarPlayProjectionTilePolicy.mayDetach(callerUid = 10_099, holderUid = 10_042))
        assertTrue(CarPlayProjectionTilePolicy.mayDetach(callerUid = 10_099, holderUid = null))
    }

    @Test
    fun tileConfig_roundsTo8ClampsBoundsFallsBackAndComputesPhysicalMm() {
        val fallback = CarPlayClusterDisplay.tileConfig(0, 0)
        assertEquals(800, fallback.widthPixels)
        assertEquals(480, fallback.heightPixels)
        assertEquals(127, fallback.widthPhysicalMm)
        assertEquals(76, fallback.heightPhysicalMm)
        assertEquals(30, fallback.fps)
        assertEquals(0, fallback.primaryInputDevice)
        assertEquals(0, fallback.features)
        assertEquals(AirPlayInsets(0, 0, 0, 0), fallback.safeArea)
        assertEquals(true, fallback.safeAreaDrawOutside)
        assertEquals(CarPlayClusterDisplay.Content.MAP.url, fallback.initialUrl)

        // Negative dimension also falls back cleanly to 800x480.
        val negFallback = CarPlayClusterDisplay.tileConfig(-10, 600, CarPlayClusterDisplay.Content.TURN_CARD)
        assertEquals(800, negFallback.widthPixels)
        assertEquals(480, negFallback.heightPixels)
        assertEquals(CarPlayClusterDisplay.Content.TURN_CARD.url, negFallback.initialUrl)

        // Arbitrary tile size rounds to multiples of 8 and computes realistic ~160 dpi physical mm.
        val rounded = CarPlayClusterDisplay.tileConfig(587, 696, CarPlayClusterDisplay.Content.INSTRUMENTS)
        assertEquals(584, rounded.widthPixels)
        assertEquals(696, rounded.heightPixels)
        assertEquals(0, rounded.widthPixels % 8)
        assertEquals(0, rounded.heightPixels % 8)
        assertEquals(93, rounded.widthPhysicalMm)
        assertEquals(110, rounded.heightPhysicalMm)
        assertEquals(CarPlayClusterDisplay.Content.INSTRUMENTS.url, rounded.initialUrl)

        // Extreme dimensions clamp safely to 240..1920 x 240..1080.
        val minClamped = CarPlayClusterDisplay.tileConfig(100, 120)
        assertEquals(240, minClamped.widthPixels)
        assertEquals(240, minClamped.heightPixels)
        assertEquals(38, minClamped.widthPhysicalMm)
        assertEquals(38, minClamped.heightPhysicalMm)

        val maxClamped = CarPlayClusterDisplay.tileConfig(3840, 2160)
        assertEquals(1920, maxClamped.widthPixels)
        assertEquals(1080, maxClamped.heightPixels)
        assertEquals(305, maxClamped.widthPhysicalMm)
        assertEquals(171, maxClamped.heightPhysicalMm)
    }

    @Test
    fun defaultMapTarget_prefersDashWhenClusterVideoOffAndClusterOtherwise() {
        assertEquals(Mg4PlaySettings.MapTarget.DASH, Mg4PlaySettings.defaultMapTarget(clusterVideoOff = true))
        assertEquals(Mg4PlaySettings.MapTarget.CLUSTER, Mg4PlaySettings.defaultMapTarget(clusterVideoOff = false))
        assertEquals(Mg4PlaySettings.MapTarget.CLUSTER, Mg4PlaySettings.MapTarget.fromKey("cluster"))
        assertEquals(Mg4PlaySettings.MapTarget.DASH, Mg4PlaySettings.MapTarget.fromKey("dash"))
        assertEquals(null, Mg4PlaySettings.MapTarget.fromKey("unknown"))
    }

    @Test
    fun streamRouter_enforcesTargetOwnershipZeroMaskForTileAndStopOrdering() {
        val events = mutableListOf<String>()
        var createdCorner = -1f
        var createdFade = -1f
        var onShownCb: ((Surface?) -> Unit)? = null
        var fakeBlit: FakeBlit? = null

        val router = CarPlayClusterStreamRouter(
            onConsumerVisible = { events += "visible:$it" },
            onFrameStateChanged = { showing, w, h, _ -> events += "frame:$showing:${w}x$h" },
            onStreamStateChanged = { events += "stream:$it" },
            blitFactory = { _, _, cornerRadius, edgeFade, onShown ->
                createdCorner = cornerRadius
                createdFade = edgeFade
                onShownCb = onShown
                FakeBlit(events).also { fakeBlit = it }
            },
        )

        val inputSurfaces = mutableListOf<Surface?>()
        router.startStream(600, 424, onCluster = false, edgeFade = true) { inputSurfaces += it }
        assertEquals(0f, createdCorner, 0f)
        assertEquals(0f, createdFade, 0f)
        assertTrue(router.isStreamActive)
        assertEquals(1, inputSurfaces.size)
        assertTrue(inputSurfaces.single() != null)
        assertEquals(listOf("stream:true"), events)

        val tileSurface = Surface(SurfaceTexture(1))
        val clusterSurface = Surface(SurfaceTexture(2))
        try {
            // Cluster owner is refused while stream is configured for tile.
            assertFalse(router.attachOutput(OutputOwner.CLUSTER, clusterSurface))
            assertFalse(router.hasActiveOutput)

            // Tile owner attaches cleanly and triggers consumer visibility.
            assertFalse(router.attachOutput(OutputOwner.TILE, tileSurface))
            assertTrue(router.hasActiveOutput)
            assertTrue(events.contains("visible:true"))

            // Live edge fade toggle is ignored on tile streams.
            router.updateEdgeFade(onCluster = true, edgeFade = false)
            assertFalse(events.any { it.startsWith("updateMask:") })

            // First frame callback notifies frame state with exact codec dimensions.
            fakeBlit!!.hasFrame = true
            onShownCb!!.invoke(tileSurface)
            assertTrue(events.contains("frame:true:600x424"))

            // Detaching with mismatched surface leaves active tile untouched.
            router.detachOutput(OutputOwner.TILE, clusterSurface)
            assertTrue(router.hasActiveOutput)

            // stopStream calls onInputSurface(null) FIRST before clearOutput & release.
            events.clear()
            router.stopStream { s -> events += "input:${if (s == null) "null" else "nonnull"}" }
            assertFalse(router.isStreamActive)
            assertEquals(
                listOf("input:null", "clearOutput", "release", "frame:false:0x0", "stream:false", "visible:false"),
                events,
            )
        } finally {
            tileSurface.release()
            clusterSurface.release()
            fakeBlit?.releaseInput()
        }
    }

    private class FakeBlit(private val events: MutableList<String>) : BlitHandle {
        private val inputTexture = SurfaceTexture(99)
        private val inputSurface = Surface(inputTexture)
        override var hasFrame: Boolean = false

        override fun start(): Surface = inputSurface

        override fun setOutput(surface: Surface): Boolean {
            events += "setOutput"
            return hasFrame
        }

        override fun clearOutput() {
            events += "clearOutput"
        }

        override fun updateMask(cornerRadius: Float, edgeFade: Float) {
            events += "updateMask:$cornerRadius:$edgeFade"
        }

        override fun release() {
            events += "release"
        }

        fun releaseInput() {
            inputSurface.release()
            inputTexture.release()
        }
    }
}
