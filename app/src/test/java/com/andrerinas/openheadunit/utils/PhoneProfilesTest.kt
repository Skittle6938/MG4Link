package com.andrerinas.openheadunit.utils

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #90: two phones sharing the car each keep their own display settings. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class PhoneProfilesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings get() = Settings(context)
    private val wife = PhoneProfiles.profileId("instance-a", "Pixel", null)
    private val husband = PhoneProfiles.profileId("instance-b", "Galaxy", null)

    @Before fun clean() {
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun end() = PhoneProfiles.sessionEnded(context)

    /** A session of [id] in which [change] is done, as the phone's driver would. */
    private fun session(id: String?, change: (Settings) -> Unit = {}) {
        PhoneProfiles.sessionStarted(context, id)
        change(settings)
        PhoneProfiles.sessionEnded(context)
    }

    @Test fun `off by default, so every phone shares the car's settings`() {
        assertFalse(settings.phoneProfiles)
        session(wife) { it.fullscreenMode = Settings.FullscreenMode.IMMERSIVE }
        session(husband)
        assertEquals(Settings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
    }

    @Test fun `each phone gets back its own display settings`() {
        settings.phoneProfiles = true
        session(wife) {
            it.fullscreenMode = Settings.FullscreenMode.IMMERSIVE
            it.dpiPixelDensity = 140
            it.clusterArrivalBattery = true
        }
        // A new phone starts from the settings as they are, then changes them for itself.
        session(husband) {
            assertEquals(Settings.FullscreenMode.IMMERSIVE, it.fullscreenMode)
            it.fullscreenMode = Settings.FullscreenMode.NAV_ONLY
            it.dpiPixelDensity = 200
            it.clusterArrivalBattery = false
        }
        PhoneProfiles.sessionStarted(context, wife)
        assertEquals(Settings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
        assertEquals(140, settings.dpiPixelDensity)
        assertEquals(true, settings.clusterArrivalBattery)
        PhoneProfiles.sessionEnded(context)
        PhoneProfiles.sessionStarted(context, husband)
        assertEquals(Settings.FullscreenMode.NAV_ONLY, settings.fullscreenMode)
        assertEquals(200, settings.dpiPixelDensity)
        assertEquals(false, settings.clusterArrivalBattery)
    }

    @Test fun `sound and connection settings stay the car's`() {
        settings.phoneProfiles = true
        session(wife) { it.guidanceHighQuality = false; it.usbWifiClient = true }
        session(husband) { it.guidanceHighQuality = true; it.usbWifiClient = false }
        PhoneProfiles.sessionStarted(context, wife)
        assertEquals(true, settings.guidanceHighQuality)
        assertEquals(false, settings.usbWifiClient)
    }

    @Test fun `a change made with no phone connected is not kept for the last phone`() {
        settings.phoneProfiles = true
        session(wife) { it.dpiPixelDensity = 140 }
        settings.dpiPixelDensity = 200
        PhoneProfiles.sessionStarted(context, wife)
        assertEquals(140, settings.dpiPixelDensity)
    }

    @Test fun `a phone is told apart by its instance id, else by its name, never by a bare Android`() {
        assertEquals("id:abc", PhoneProfiles.profileId("abc", "Pixel", "Google"))
        assertEquals("name:Pixel", PhoneProfiles.profileId(null, "Pixel", "Google"))
        assertEquals("name:Google", PhoneProfiles.profileId(null, "Android", "Google"))
        assertNull(PhoneProfiles.profileId(null, "Android", null))
        assertNull(PhoneProfiles.profileId("", " ", ""))
    }

    @Test fun `a phone without a profile id keeps the car's settings`() {
        settings.phoneProfiles = true
        session(wife) { it.dpiPixelDensity = 140 }
        session(null) { it.dpiPixelDensity = 200 }
        assertEquals(200, settings.dpiPixelDensity)
        PhoneProfiles.sessionStarted(context, wife)
        assertEquals(140, settings.dpiPixelDensity)
    }

    @Test fun `every key a profile holds is a real setting`() {
        settings.phoneProfiles = true
        settings.fullscreenMode = Settings.FullscreenMode.IMMERSIVE
        settings.dpiPixelDensity = 140
        settings.nightMode = Settings.NightMode.NIGHT
        settings.extraMap = false
        settings.mapTheme = Settings.MAP_THEME_DARK
        settings.clusterMapDpi = 120
        settings.tileMapDpi = 200
        settings.clusterArrivalBattery = true
        settings.clusterEdgeFade = false
        settings.clusterMedia = true
        settings.carPullDownOverAndroidAuto = true
        val stored = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).all.keys
        assertEquals(emptySet<String>(), PhoneProfiles.KEYS - stored)
    }
}
