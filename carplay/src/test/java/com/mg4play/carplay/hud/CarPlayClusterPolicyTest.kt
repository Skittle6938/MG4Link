package com.mg4play.carplay.hud

import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.saic.SaicCarAudioSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayClusterPolicyTest {

    /** GLSL ES 1.00 section 3.6 reserved keywords that the MG4 GPU driver rejects at runtime. */
    private val glslReserved = setOf(
        "asm", "class", "union", "enum", "typedef", "template", "this", "packed", "goto", "switch", "default",
        "inline", "noinline", "volatile", "public", "static", "extern", "external", "interface", "flat",
        "long", "short", "double", "half", "fixed", "unsigned", "superp", "input", "output",
        "hvec2", "hvec3", "hvec4", "dvec2", "dvec3", "dvec4", "fvec2", "fvec3", "fvec4",
        "sampler1D", "sampler3D", "sampler1DShadow", "sampler2DShadow", "sampler2DRect", "sampler3DRect",
        "sampler2DRectShadow", "sizeof", "cast", "namespace", "using",
    )

    @Test
    fun mapVisible_onlyOnNavigationTabFreshNotInReverseAndScreenOn() {
        assertTrue(CarPlayClusterPolicy.mapVisible(tab = 1, tabAgeMs = 100, gearRaw = 4, screenOn = true))
        assertTrue(CarPlayClusterPolicy.mapVisible(tab = 1, tabAgeMs = 1_000, gearRaw = null, screenOn = true))
        assertFalse(CarPlayClusterPolicy.mapVisible(tab = 2, tabAgeMs = 100, gearRaw = 4, screenOn = true))
        assertFalse(CarPlayClusterPolicy.mapVisible(tab = null, tabAgeMs = 100, gearRaw = 4, screenOn = true))
        assertFalse(CarPlayClusterPolicy.mapVisible(tab = 1, tabAgeMs = 1_001, gearRaw = 4, screenOn = true))
        assertFalse(CarPlayClusterPolicy.mapVisible(tab = 1, tabAgeMs = 100, gearRaw = 2, screenOn = true))
        assertFalse(CarPlayClusterPolicy.mapVisible(tab = 1, tabAgeMs = 100, gearRaw = 4, screenOn = false))
    }

    @Test
    fun mediaVisible_onlyOnMediaTabWhenEnabledWithTrackNoOtherSourceNotReverseAndScreenOn() {
        fun check(
            enabled: Boolean = true,
            hasTrack: Boolean = true,
            otherSource: Boolean = false,
            tab: Int? = CarPlayClusterPolicy.TAB_MEDIA,
            age: Long = 100L,
            gear: Int? = 4,
            screenOn: Boolean = true,
        ) = CarPlayClusterPolicy.mediaVisible(enabled, hasTrack, otherSource, tab, age, gear, screenOn)

        assertTrue(check())
        assertTrue(check(gear = null))
        assertFalse(check(enabled = false))
        assertFalse(check(hasTrack = false))
        assertFalse(check(otherSource = true))
        assertFalse(check(tab = CarPlayClusterPolicy.TAB_NAVIGATION))
        assertFalse(check(tab = null))
        assertFalse(check(age = 2_000L))
        assertFalse(check(gear = CarPlayClusterPolicy.RAW_REVERSE))
        assertFalse(check(screenOn = false))
    }

    @Test
    fun isOtherCarSource_treatsCarPlayBusesAsOwnAndRadioBtUsbAaAsOther() {
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(null))
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(0))
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(-1))
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(SaicCarAudioSource.SRC_CARPLAY))
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(SaicCarAudioSource.SRC_CARPLAY_NAVI))
        assertFalse(CarPlayClusterPolicy.isOtherCarSource(SaicCarAudioSource.SRC_CARPLAY_PHONE))

        for (other in listOf(1, 2, 3, 4, SaicCarAudioSource.SRC_BT, SaicCarAudioSource.SRC_USB1, SaicCarAudioSource.SRC_USB2, 18, SaicCarAudioSource.SRC_ANDROID_AUTO)) {
            assertTrue("Expected source $other to count as other source", CarPlayClusterPolicy.isOtherCarSource(other))
        }
    }

    @Test
    fun clusterMediaOverlay_resolveCarSourceIgnoresSticky50WhenIdle() {
        // Sticky lastSource == 50 from a previous drive must NOT keep the overlay alive while idle.
        assertNull(
            CarPlayClusterMediaOverlay.resolveCarSource(
                currentSource = null,
                lastSource = SaicCarAudioSource.SRC_CARPLAY,
                phase = ProjectionCoexistenceContract.PHASE_IDLE,
            ),
        )
        // Active session keeps 50 as CarPlay's own source.
        assertEquals(
            SaicCarAudioSource.SRC_CARPLAY,
            CarPlayClusterMediaOverlay.resolveCarSource(
                currentSource = null,
                lastSource = SaicCarAudioSource.SRC_CARPLAY,
                phase = ProjectionCoexistenceContract.PHASE_CONNECTED,
            ),
        )
        // Other sticky sources (e.g. BT=5) still pass through so external audio hides the overlay.
        assertEquals(
            SaicCarAudioSource.SRC_BT,
            CarPlayClusterMediaOverlay.resolveCarSource(
                currentSource = null,
                lastSource = SaicCarAudioSource.SRC_BT,
                phase = ProjectionCoexistenceContract.PHASE_IDLE,
            ),
        )
        // Live currentSource takes precedence over lastSource.
        assertEquals(
            SaicCarAudioSource.SRC_CARPLAY,
            CarPlayClusterMediaOverlay.resolveCarSource(
                currentSource = SaicCarAudioSource.SRC_CARPLAY,
                lastSource = SaicCarAudioSource.SRC_BT,
                phase = ProjectionCoexistenceContract.PHASE_CONNECTED,
            ),
        )
    }

    @Test
    fun isOtherPlayingSession_andExternalSourceCombination() {
        val own = "com.allgo.carplay.service"
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession(own, isPlaying = true, ownPackageName = own))
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession("com.allgo.carplay.service.phone", isPlaying = true, ownPackageName = "com.allgo.carplay.service.phone"))
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession("com.allgo.remoteui.mediabrowserservice", isPlaying = true, ownPackageName = own))
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession("com.allgo.rui", isPlaying = true, ownPackageName = own))
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession("com.mg4radio.app", isPlaying = false, ownPackageName = own))
        assertFalse(CarPlayClusterPolicy.isOtherPlayingSession(null, isPlaying = true, ownPackageName = own))

        assertTrue(CarPlayClusterPolicy.isOtherPlayingSession("com.android.bluetooth", isPlaying = true, ownPackageName = own))
        assertTrue(CarPlayClusterPolicy.isOtherPlayingSession("com.saicmotor.radio", isPlaying = true, ownPackageName = own))
        assertTrue(CarPlayClusterPolicy.isOtherPlayingSession("com.mg4radio.app", isPlaying = true, ownPackageName = own))

        assertFalse(CarPlayClusterPolicy.otherSourceDetected(radioPlaying = false, carSource = 50, otherSessionPlaying = false))
        assertFalse(CarPlayClusterPolicy.otherSourceDetected(radioPlaying = null, carSource = 52, otherSessionPlaying = false))
        assertTrue(CarPlayClusterPolicy.otherSourceDetected(radioPlaying = true, carSource = 50, otherSessionPlaying = false))
        assertTrue(CarPlayClusterPolicy.otherSourceDetected(radioPlaying = false, carSource = 5, otherSessionPlaying = false))
        assertTrue(CarPlayClusterPolicy.otherSourceDetected(radioPlaying = false, carSource = 50, otherSessionPlaying = true))

        assertTrue(CarPlayClusterPolicy.clearsOtherSource(wasPlaying = false, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = 100L))
        assertFalse(CarPlayClusterPolicy.clearsOtherSource(wasPlaying = true, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = 500L))
        assertTrue(CarPlayClusterPolicy.clearsOtherSource(wasPlaying = true, isPlaying = true, otherSourceActive = true, otherSourceAgeMs = CarPlayClusterPolicy.OTHER_SOURCE_RESUME_GRACE_MS))
        assertFalse(CarPlayClusterPolicy.clearsOtherSource(wasPlaying = false, isPlaying = false, otherSourceActive = true, otherSourceAgeMs = 10_000L))
    }

    @Test
    fun boundsPositionResolutionMaskAndCropGeometry() {
        assertArrayEquals(intArrayOf(482, 126, 260), CarPlayClusterPolicy.bounds(800, 480))
        assertArrayEquals(intArrayOf(0, 0, 0), CarPlayClusterPolicy.bounds(0, 0))
        assertArrayEquals(intArrayOf(0, 0, 200), CarPlayClusterPolicy.bounds(200, 200))

        assertEquals(12_500L, CarPlayClusterPolicy.positionMs(10_000L, 1_000L, 3_500L, playing = true, durationMs = 200_000L))
        assertEquals(10_000L, CarPlayClusterPolicy.positionMs(10_000L, 1_000L, 3_500L, playing = false, durationMs = 200_000L))
        assertEquals(200_000L, CarPlayClusterPolicy.positionMs(199_000L, 0L, 5_000L, playing = true, durationMs = 200_000L))

        val (resW, resH) = CarPlayClusterPolicy.clusterMapResolution()
        assertEquals(520, resW)
        assertEquals(520, resH)
        assertEquals(0, resW % 8)
        assertEquals(0, resH % 8)

        assertEquals(12f to 16f, CarPlayClusterPolicy.mask(260, fade = true))
        assertEquals(12f to 0f, CarPlayClusterPolicy.mask(260, fade = false))
        assertEquals(24f to 32f, CarPlayClusterPolicy.mask(520, fade = true))
        assertEquals(24f to 0f, CarPlayClusterPolicy.mask(520, fade = false))

        assertEquals(CarPlayClusterCrop.Viewport(0, 0, 260, 260, scaled = true), CarPlayClusterCrop.viewport(260, 260, 520, 520))
        assertEquals(CarPlayClusterCrop.Viewport(0, 0, 260, 260, scaled = false), CarPlayClusterCrop.viewport(260, 260, 260, 260))
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), CarPlayClusterCrop.texCoords(520, 520, 0, 0, 520, 520), 1e-6f)
    }

    @Test
    fun glslShaders_avoidReservedKeywordsAndDeclareFragmentFloatPrecision() {
        assertEquals(setOf("VERTEX", "FRAGMENT"), CarPlayClusterShaders.ALL.keys)
        for ((name, source) in CarPlayClusterShaders.ALL) {
            val bad = shaderWords(source).filter { it in glslReserved || "__" in it }
            assertEquals("$name uses GLSL ES reserved identifiers", emptyList<String>(), bad)
        }
        val fragments = CarPlayClusterShaders.ALL.filterValues { "gl_FragColor" in it }
        assertEquals(setOf("FRAGMENT"), fragments.keys)
        for ((name, source) in fragments) {
            assertTrue(name, Regex("precision\\s+(lowp|mediump|highp)\\s+float\\s*;").containsMatchIn(source))
        }
    }

    private fun shaderWords(source: String): List<String> {
        val code = source.lines()
            .filterNot { it.trim().startsWith("#") }
            .joinToString("\n")
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//.*"), "")
        return Regex("[A-Za-z_][A-Za-z0-9_]*").findAll(code).map { it.value }.toList()
    }
}
