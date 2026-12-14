package com.andrerinas.openheadunit.utils

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #90: two phones sharing the car each keep their own display and connection settings. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class PhoneProfilesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings get() = Settings(context)
    private val car get() = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
    private val profiles get() = context.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE)

    /** How a phone presents itself: its Bluetooth address when MG4Link has it, its instance id, its name. */
    private data class Phone(val address: String?, val instance: String?, val name: String?)

    private val wife = Phone("AA:BB:CC:00:00:01", "instance-a", "Pixel")
    private val husband = Phone("AA:BB:CC:00:00:02", "instance-b", "Galaxy")
    private val wifeId = PhoneProfiles.addressId(wife.address!!)
    private val husbandId = PhoneProfiles.addressId(husband.address!!)

    @Before fun clean() {
        PhoneProfiles.sessionEnded(context)
        car.edit().clear().commit()
        profiles.edit().clear().commit()
    }

    @After fun end() = PhoneProfiles.sessionEnded(context)

    private fun start(phone: Phone?) =
        PhoneProfiles.sessionStarted(context, phone?.address, phone?.instance, phone?.name ?: "Android", null)

    /** A session of [phone] in which [change] is done, as the phone's driver would. */
    private fun session(phone: Phone?, change: (Settings) -> Unit = {}) {
        start(phone)
        change(settings)
        PhoneProfiles.sessionEnded(context)
    }

    @Test fun `off by default, so every phone shares the car's settings`() {
        assertFalse(settings.phoneProfiles)
        session(wife) { it.fullscreenMode = Settings.FullscreenMode.IMMERSIVE }
        session(husband)
        assertEquals(Settings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
        assertTrue(PhoneProfiles.allowsWireless(context, wife.address, userAsked = false))
    }

    @Test fun `each phone gets back its own display settings`() {
        settings.phoneProfiles = true
        session(wife) {
            it.fullscreenMode = Settings.FullscreenMode.IMMERSIVE
            it.dpiPixelDensity = 140
            it.clusterArrivalBattery = true
            it.mapTarget = Settings.MAP_TARGET_DASH
            it.resolutionId = Settings.Resolution._1280x720.id
        }
        // A new phone starts from the other phones' settings, the ones from when the option was turned on.
        session(husband) {
            assertEquals(Settings.FullscreenMode.NAV_ONLY, it.fullscreenMode)
            it.dpiPixelDensity = 200
            it.mapTarget = Settings.MAP_TARGET_CLUSTER
        }
        start(wife)
        assertEquals(Settings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
        assertEquals(140, settings.dpiPixelDensity)
        assertEquals(true, settings.clusterArrivalBattery)
        assertEquals(Settings.MAP_TARGET_DASH, settings.mapTarget)
        assertEquals(Settings.Resolution._1280x720.id, settings.resolutionId)
        PhoneProfiles.sessionEnded(context)
        start(husband)
        assertEquals(200, settings.dpiPixelDensity)
        assertEquals(Settings.MAP_TARGET_CLUSTER, settings.mapTarget)
        assertEquals(Settings.Resolution._1920x1080.id, settings.resolutionId)
        // 30 frames per second for every phone: there is no choice any more.
        assertEquals(30, settings.fpsLimit)
    }

    @Test fun `each phone gets back its own charging margins for Maps, the rest of the Maps tab stays the car's`() {
        settings.phoneProfiles = true
        session(wife) {
            it.evMinChargerArrivalPercent = 25
            it.evDestinationArrivalPercent = 40
            it.tripRecording = true
        }
        session(husband) {
            // A new phone starts from the other phones' margins: Google's own.
            assertEquals(0, it.evMinChargerArrivalPercent)
            it.evMinChargerArrivalPercent = 15
            it.tripRecording = false
        }
        // Set from the settings screen while another phone is connected.
        PhoneProfiles.settingsOf(context, wifeId).evDestinationArrivalPercent = 35
        start(wife)
        assertEquals(25, settings.evMinChargerArrivalPercent)
        assertEquals(35, settings.evDestinationArrivalPercent)
        assertFalse(settings.tripRecording)
        PhoneProfiles.sessionEnded(context)
        start(husband)
        assertEquals(15, settings.evMinChargerArrivalPercent)
        assertEquals(0, settings.evDestinationArrivalPercent)
    }

    @Test fun `sound and the car's Wi-Fi stay the car's`() {
        settings.phoneProfiles = true
        session(wife) { it.guidanceHighQuality = false; it.usbWifiClient = true }
        session(husband) { it.guidanceHighQuality = true; it.usbWifiClient = false }
        start(wife)
        assertEquals(true, settings.guidanceHighQuality)
        assertEquals(false, settings.usbWifiClient)
    }

    @Test fun `a change made with no phone connected is not kept for the last phone`() {
        settings.phoneProfiles = true
        session(wife) { it.dpiPixelDensity = 140 }
        settings.dpiPixelDensity = 200
        start(wife)
        assertEquals(140, settings.dpiPixelDensity)
    }

    @Test fun `a phone is told apart by its instance id, else by its name, never by a bare Android`() {
        assertEquals("id:abc", PhoneProfiles.profileId("abc", "Pixel", "Google"))
        assertEquals("name:Pixel", PhoneProfiles.profileId(null, "Pixel", "Google"))
        assertEquals("name:Google", PhoneProfiles.profileId(null, "Android", "Google"))
        assertNull(PhoneProfiles.profileId(null, "Android", null))
        assertNull(PhoneProfiles.profileId("", " ", ""))
        assertEquals("bt:AA:BB:CC:00:00:01", PhoneProfiles.addressId(" aa:bb:cc:00:00:01 "))
    }

    @Test fun `a phone that cannot be told apart gets the other phones' settings`() {
        settings.phoneProfiles = true
        session(wife) { it.dpiPixelDensity = 140 }
        session(null) { it.dpiPixelDensity = 200 }
        start(wife)
        assertEquals(140, settings.dpiPixelDensity)
        PhoneProfiles.sessionEnded(context)
        // A new phone starts from them.
        start(husband)
        assertEquals(200, settings.dpiPixelDensity)
    }

    @Test fun `every key a profile holds is a real setting`() {
        settings.fullscreenMode = Settings.FullscreenMode.IMMERSIVE
        settings.dpiPixelDensity = 140
        settings.nightMode = Settings.NightMode.NIGHT
        settings.carPullDownOverAndroidAuto = true
        settings.resolutionId = Settings.Resolution._1280x720.id
        settings.extraMap = false
        settings.mapTarget = Settings.MAP_TARGET_DASH
        settings.mapTheme = Settings.MAP_THEME_DARK
        settings.clusterMapDpi = 120
        settings.tileMapDpi = 200
        settings.clusterArrivalBattery = true
        settings.clusterEdgeFade = false
        settings.clusterMedia = true
        settings.clusterAdvancedGuidance = true
        settings.evMinChargerArrivalPercent = 20
        settings.evDestinationArrivalPercent = 30
        settings.connectionModes = setOf(Settings.ConnectionMode.USB)
        settings.autoStartOnBoot = false
        settings.openProjectionOnConnect = false
        val stored = car.all.keys
        assertEquals(emptySet<String>(), PhoneProfiles.KEYS - stored)
        assertEquals(emptySet<String>(), PhoneProfiles.CONNECTION_KEYS - stored)
    }

    @Test fun `a phone known by its instance id over USB keeps its settings once its address is known`() {
        settings.phoneProfiles = true
        session(wife.copy(address = null)) { it.dpiPixelDensity = 140 }
        session(wife) { assertEquals(140, it.dpiPixelDensity) }
        assertEquals(listOf(wifeId), PhoneProfiles.phones(context))
        // Over USB again with no address: found by its instance id.
        settings.dpiPixelDensity = 200
        start(wife.copy(address = null))
        assertEquals(140, settings.dpiPixelDensity)
        assertEquals(wifeId, PhoneProfiles.activeId)
    }

    @Test fun `each phone connects wirelessly and by itself or not, by its own settings`() {
        settings.phoneProfiles = true
        session(wife)
        session(husband)
        PhoneProfiles.settingsOf(context, wifeId).connectionModes = setOf(Settings.ConnectionMode.USB)
        PhoneProfiles.settingsOf(context, husbandId).autoStartOnBoot = false
        // The car's own settings did not change.
        assertTrue(settings.connectionModes.contains(Settings.ConnectionMode.WIFI))
        assertTrue(settings.autoStartOnBoot)
        assertFalse(PhoneProfiles.allowsWireless(context, wife.address, userAsked = true))
        assertFalse(PhoneProfiles.allowsWireless(context, husband.address, userAsked = false))
        assertTrue(PhoneProfiles.allowsWireless(context, husband.address, userAsked = true))
        // A phone without settings of its own follows the car's.
        assertTrue(PhoneProfiles.allowsWireless(context, "AA:BB:CC:00:00:03", userAsked = false))
        settings.autoStartOnBoot = false
        assertFalse(PhoneProfiles.allowsWireless(context, "AA:BB:CC:00:00:03", userAsked = false))
    }

    @Test fun `wireless and starting with the car are on as long as one phone wants them`() {
        settings.connectionModes = setOf(Settings.ConnectionMode.USB)
        settings.autoStartOnBoot = false
        assertFalse(PhoneProfiles.anyWireless(context))
        assertFalse(Settings.startsWithCar(context))
        settings.phoneProfiles = true
        session(wife)
        assertFalse(PhoneProfiles.anyWireless(context))
        val wifeSettings = PhoneProfiles.settingsOf(context, wifeId)
        wifeSettings.connectionModes = setOf(Settings.ConnectionMode.USB, Settings.ConnectionMode.WIFI)
        assertTrue(PhoneProfiles.anyWireless(context))
        assertFalse(PhoneProfiles.anyStartsWireless(context))
        wifeSettings.autoStartOnBoot = true
        assertTrue(PhoneProfiles.anyStartsWireless(context))
        assertTrue(Settings.startsWithCar(context))
        // Off, only the car's settings count again.
        settings.phoneProfiles = false
        assertFalse(PhoneProfiles.anyWireless(context))
        assertFalse(Settings.startsWithCar(context))
    }

    @Test fun `whether Android Auto takes the screen is the connected phone's own choice`() {
        settings.phoneProfiles = true
        session(wife)
        PhoneProfiles.settingsOf(context, wifeId).openProjectionOnConnect = false
        assertTrue(settings.openProjectionOnConnect)
        assertTrue(PhoneProfiles.opensScreen(context, carValue = true))
        start(wife)
        assertFalse(PhoneProfiles.opensScreen(context, carValue = true))
        PhoneProfiles.sessionEnded(context)
        start(husband)
        assertTrue(PhoneProfiles.opensScreen(context, carValue = true))
    }

    @Test fun `the settings screen changes another phone's settings without touching the connected one's`() {
        settings.phoneProfiles = true
        session(wife) { it.dpiPixelDensity = 140 }
        start(husband)
        settings.dpiPixelDensity = 200
        val wifeSettings = PhoneProfiles.settingsOf(context, wifeId)
        assertEquals(140, wifeSettings.dpiPixelDensity)
        wifeSettings.dpiPixelDensity = 160
        wifeSettings.nightMode = Settings.NightMode.NIGHT
        // The connected phone's, the live ones, did not move.
        assertEquals(200, settings.dpiPixelDensity)
        assertEquals(Settings.NightMode.AUTO, settings.nightMode)
        // The connected phone's own through the screen are the live ones.
        PhoneProfiles.settingsOf(context, husbandId).dpiPixelDensity = 120
        assertEquals(120, settings.dpiPixelDensity)
        PhoneProfiles.sessionEnded(context)
        start(wife)
        assertEquals(160, settings.dpiPixelDensity)
        assertEquals(Settings.NightMode.NIGHT, settings.nightMode)
    }

    @Test fun `the other phones' connection settings are the car's own`() {
        settings.phoneProfiles = true
        val others = PhoneProfiles.settingsOf(context, PhoneProfiles.OTHERS)
        others.autoStartOnBoot = false
        assertFalse(settings.autoStartOnBoot)
        // Their display settings are their own, and a new phone starts from them.
        others.dpiPixelDensity = 120
        assertEquals(0, settings.dpiPixelDensity)
        start(wife)
        assertEquals(120, settings.dpiPixelDensity)
    }

    @Test fun `a profile from before keeps the current value of a newer setting instead of its default`() {
        settings.phoneProfiles = true
        settings.mapTarget = Settings.MAP_TARGET_DASH
        // As 2.2.8-beta24 left it: no map target, no list of what it holds.
        profiles.edit().putBoolean("id:instance-a/known", true).putInt("id:instance-a/${Settings.KEY_DPI_PIXEL_DENSITY}", 140).commit()
        start(wife.copy(address = null))
        assertEquals(140, settings.dpiPixelDensity)
        assertEquals(Settings.MAP_TARGET_DASH, settings.mapTarget)
        PhoneProfiles.sessionEnded(context)
        settings.mapTarget = Settings.MAP_TARGET_CLUSTER
        start(wife.copy(address = null))
        assertEquals(Settings.MAP_TARGET_DASH, settings.mapTarget)
    }

    @Test fun `turned on during a session, the connected phone gets its settings at once`() {
        start(wife)
        assertNull(PhoneProfiles.activeId)
        settings.phoneProfiles = true
        assertEquals(wifeId, PhoneProfiles.activeId)
        assertEquals("Pixel", PhoneProfiles.name(context, wifeId))
        settings.phoneProfiles = false
        assertNull(PhoneProfiles.activeId)
    }

    @Test fun `the settings screen shows the connected phone first, else the last one`() {
        settings.phoneProfiles = true
        assertEquals(PhoneProfiles.OTHERS, PhoneProfiles.shownFirst(context))
        session(wife)
        session(husband)
        assertEquals(husbandId, PhoneProfiles.shownFirst(context))
        start(wife)
        assertEquals(wifeId, PhoneProfiles.shownFirst(context))
        // Sorted by name.
        assertEquals(listOf(husbandId, wifeId), PhoneProfiles.phones(context))
    }
}
