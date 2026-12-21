package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Test

class TouchCoordinateMapperTest {

    @Test
    fun `touch mapping uses actual input surface width`() {
        val point = TouchCoordinateMapper.map(
            rawX = 1200f,
            rawY = 540f,
            inputSurfaceWidth = 2400f,
            inputSurfaceHeight = 1080f,
            negotiatedWidth = 1920,
            negotiatedHeight = 1080,
            marginWidth = 0f,
            marginHeight = 0f,
            stretchToFill = true,
            hudMirroring = false
        )

        assertEquals(960, point.x)
        assertEquals(540, point.y)
    }

    @Test
    fun `touch mapping accounts for android auto vertical margin`() {
        val point = TouchCoordinateMapper.map(
            rawX = 1200f,
            rawY = 540f,
            inputSurfaceWidth = 2400f,
            inputSurfaceHeight = 1080f,
            negotiatedWidth = 1920,
            negotiatedHeight = 1080,
            marginWidth = 0f,
            marginHeight = 194f,
            stretchToFill = true,
            hudMirroring = false
        )

        assertEquals(960, point.x)
        assertEquals(443, point.y)
    }

    @Test
    fun `touch mapping mirrors horizontal coordinates for hud mirroring`() {
        val point = TouchCoordinateMapper.map(
            rawX = 240f,
            rawY = 540f,
            inputSurfaceWidth = 2400f,
            inputSurfaceHeight = 1080f,
            negotiatedWidth = 1920,
            negotiatedHeight = 1080,
            marginWidth = 0f,
            marginHeight = 0f,
            stretchToFill = true,
            hudMirroring = true
        )

        assertEquals(1728, point.x)
        assertEquals(540, point.y)
    }

    @Test
    fun `touch mapping stays 1_1 across live MG4 IMMERSIVE and NAV_ONLY height toggle`() {
        // IMMERSIVE: 1920x720 usable inside 1920x1080 stream -> heightMargin=360 (uiH=720)
        val immersiveTop = TouchCoordinateMapper.map(
            rawX = 960f, rawY = 0f,
            inputSurfaceWidth = 1920f, inputSurfaceHeight = 720f,
            negotiatedWidth = 1920, negotiatedHeight = 1080,
            marginWidth = 0f, marginHeight = 360f,
            stretchToFill = false, hudMirroring = false
        )
        val immersiveBottom = TouchCoordinateMapper.map(
            rawX = 960f, rawY = 720f,
            inputSurfaceWidth = 1920f, inputSurfaceHeight = 720f,
            negotiatedWidth = 1920, negotiatedHeight = 1080,
            marginWidth = 0f, marginHeight = 360f,
            stretchToFill = false, hudMirroring = false
        )
        assertEquals(TouchCoordinate(960, 0), immersiveTop)
        assertEquals(TouchCoordinate(960, 720), immersiveBottom)

        // NAV_ONLY: 1920x640 usable inside 1920x1080 stream -> heightMargin=440 (uiH=640)
        val navTop = TouchCoordinateMapper.map(
            rawX = 960f, rawY = 0f,
            inputSurfaceWidth = 1920f, inputSurfaceHeight = 640f,
            negotiatedWidth = 1920, negotiatedHeight = 1080,
            marginWidth = 0f, marginHeight = 440f,
            stretchToFill = false, hudMirroring = false
        )
        val navCenter = TouchCoordinateMapper.map(
            rawX = 960f, rawY = 320f,
            inputSurfaceWidth = 1920f, inputSurfaceHeight = 640f,
            negotiatedWidth = 1920, negotiatedHeight = 1080,
            marginWidth = 0f, marginHeight = 440f,
            stretchToFill = false, hudMirroring = false
        )
        val navBottom = TouchCoordinateMapper.map(
            rawX = 960f, rawY = 640f,
            inputSurfaceWidth = 1920f, inputSurfaceHeight = 640f,
            negotiatedWidth = 1920, negotiatedHeight = 1080,
            marginWidth = 0f, marginHeight = 440f,
            stretchToFill = false, hudMirroring = false
        )
        assertEquals(TouchCoordinate(960, 0), navTop)
        assertEquals(TouchCoordinate(960, 320), navCenter)
        assertEquals(TouchCoordinate(960, 640), navBottom)
    }

    @Test
    fun `live height resize policy allows IMMERSIVE and NAV_ONLY without reconnect`() {
        org.junit.Assert.assertTrue(
            com.andrerinas.openheadunit.utils.HeadUnitScreenConfig.canResizeHeightInPlace(
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.IMMERSIVE,
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.NAV_ONLY
            )
        )
        org.junit.Assert.assertTrue(
            com.andrerinas.openheadunit.utils.HeadUnitScreenConfig.canResizeHeightInPlace(
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.NAV_ONLY,
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.IMMERSIVE
            )
        )
        org.junit.Assert.assertFalse(
            com.andrerinas.openheadunit.utils.HeadUnitScreenConfig.canResizeHeightInPlace(
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.NONE,
                com.andrerinas.openheadunit.utils.Settings.FullscreenMode.IMMERSIVE
            )
        )
    }
}
