package com.evsuite.hardware.saic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SaicCarAudioSourceTest {

    @Test
    fun `carplay and android auto source constants match SAIC head unit codes`() {
        assertEquals("com.allgo.app.androidauto", SaicCarAudioSource.PKG_ALLGO_ANDROID_AUTO)
        assertEquals("com.allgo.carplay.service", SaicCarAudioSource.PKG_ALLGO_CARPLAY)
        assertEquals(50, SaicCarAudioSource.SRC_CARPLAY)
        assertEquals(52, SaicCarAudioSource.SRC_CARPLAY_NAVI)
        assertEquals(53, SaicCarAudioSource.SRC_CARPLAY_PHONE)
        assertEquals(70, SaicCarAudioSource.SRC_ANDROID_AUTO)
    }

    @Test
    fun `null context safely reports neither source active`() {
        assertFalse(SaicCarAudioSource.isAndroidAuto(null))
        assertFalse(SaicCarAudioSource.isCarPlay(null))
    }
}
