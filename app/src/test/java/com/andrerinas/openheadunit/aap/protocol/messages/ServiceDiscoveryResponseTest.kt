package com.andrerinas.openheadunit.aap.protocol.messages

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.ClusterSinkProbe
import com.andrerinas.openheadunit.aap.GuidanceRate
import com.andrerinas.openheadunit.aap.SessionMusicCodec
import com.andrerinas.openheadunit.aap.protocol.AudioConfigs
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * What MG4Link tells the phone when Android Auto starts: the channels the car offers and how. Each
 * part has its own tests; this one checks that they all still reach the message the phone reads.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w1920dp-h720dp-land-mdpi")
class ServiceDiscoveryResponseTest {

    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val settings: Settings get() = App.provide(app).settings

    @Before
    fun setUp() {
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        settings.bluetoothAddress = "00:11:22:33:44:55"
        settings.mapTarget = Settings.MAP_TARGET_CLUSTER
    }

    /** The session state the message sets lives as long as the test JVM: back to how a fresh start has it. */
    @After
    fun tearDown() {
        GuidanceRate.endSession(0)
        AudioConfigs.guidanceSampleRate = GuidanceRate.STANDARD
        SessionMusicCodec.aac = false
    }

    private fun discovery(): Control.ServiceDiscoveryResponse =
        ServiceDiscoveryResponse(app).parse(Control.ServiceDiscoveryResponse.newBuilder()).build()

    private fun Control.ServiceDiscoveryResponse.service(id: Int) = servicesList.single { it.id == id }

    @Test
    fun `the phone is offered every channel the car plays, the extra map's display and keys last`() {
        val ids = discovery().servicesList.map { it.id }
        // Last, as aa-proxy-rs appends the displays it adds (#77); without its keys the phone refuses the display.
        assertEquals(
            listOf(Channel.ID_SEN, Channel.ID_VID, Channel.ID_INP, Channel.ID_AU2, Channel.ID_AU1, Channel.ID_AUD,
                Channel.ID_MIC, Channel.ID_BTH, Channel.ID_MPB, Channel.ID_NAV, ClusterSinkProbe.CHANNEL, ClusterSinkProbe.INPUT_CHANNEL),
            ids,
        )
    }

    @Test
    fun `the extra map is declared only when it is on and has somewhere to go`() {
        fun declared() = discovery().servicesList.any { ClusterSinkProbe.owns(it.id) }
        settings.extraMap = false
        assertFalse(declared())
        settings.extraMap = true
        // In another app's tile, before that app gave its size.
        settings.mapTarget = Settings.MAP_TARGET_DASH
        assertFalse(declared())
    }

    /** #20: up to beta18 the fuel type went one field too low and Maps offered petrol stations. */
    @Test
    fun `the car is electric with Type 2 and CCS2 sockets, and gives its sensors`() {
        val sensors = discovery().service(Channel.ID_SEN).sensorSourceService
        // Read back on the wire, by the Android Auto protocol's field numbers, not by our .proto's names.
        val wire = com.google.protobuf.UnknownFieldSet.parseFrom(sensors.toByteArray())
        assertEquals(listOf(10L), wire.getField(3).varintList) // ELECTRIC
        assertEquals(listOf(2L, 5L), wire.getField(4).varintList) // Type 2, CCS2
        val types = sensors.sensorsList.map { it.type }
        assertTrue(types.containsAll(listOf(Sensors.SensorType.DRIVING_STATUS, Sensors.SensorType.LOCATION, Sensors.SensorType.NIGHT)))
    }

    /** The standard fuel sensor (6), read by apps through the Car App Library, goes with the battery for Maps. */
    @Test
    fun `the battery level other apps read is offered with the battery for Maps, not without it`() {
        fun numbers(): List<Long> {
            val sensors = discovery().service(Channel.ID_SEN).sensorSourceService
            // Read back on the wire: sensors are field 1, each one's type its field 1.
            return com.google.protobuf.UnknownFieldSet.parseFrom(sensors.toByteArray()).getField(1).lengthDelimitedList
                .map { com.google.protobuf.UnknownFieldSet.parseFrom(it).getField(1).varintList.single() }
        }
        settings.batteryForGoogleMaps = true
        assertTrue(numbers().containsAll(listOf(6L, 23L, 25L, 26L)))
        assertEquals(1, numbers().count { it == 6L })
        settings.batteryForGoogleMaps = false
        assertFalse(numbers().any { it in listOf(6L, 23L, 25L, 26L) })
    }

    /** #85: as the car's own Android Auto, and 16 kHz once the phone refused it twice. */
    @Test
    fun `the guidance voice is asked at 48 kHz mono, 16 kHz when refused or switched off`() {
        fun guidance() = discovery().service(Channel.ID_AU1).mediaSinkService.audioConfigsList.single()
        assertEquals(GuidanceRate.HIGH, guidance().sampleRate)
        assertEquals(1, guidance().numberOfChannels)
        settings.guidanceRefusals = GuidanceRate.LIMIT
        assertEquals(GuidanceRate.STANDARD, guidance().sampleRate)
        settings.guidanceHighQuality = false
        assertEquals(GuidanceRate.STANDARD, guidance().sampleRate)
        assertEquals(Media.AudioStreamType.SPEECH, discovery().service(Channel.ID_AU1).mediaSinkService.audioType)
    }

    @Test
    fun `the screen runs at 30 frames a second with one frame of decoder depth`() {
        val video = discovery().service(Channel.ID_VID).mediaSinkService
        assertTrue(video.videoConfigsCount > 0)
        for (config in video.videoConfigsList) {
            assertEquals(Control.Service.MediaSinkService.VideoConfiguration.VideoFrameRateType._30, config.frameRate)
            assertEquals(1, config.decoderAdditionalDepth)
        }
        assertTrue(discovery().service(Channel.ID_INP).inputSourceService.keycodesSupportedCount > 0)
    }

    /** #105: without it Android Auto adds an Exit button since MG4Link asks protocol 7.0. */
    @Test
    fun `the screen says the car has its own way back, with the margins it had`() {
        val video = discovery().service(Channel.ID_VID).mediaSinkService
        for (config in video.videoConfigsList) {
            // Read back on the wire: control.proto does not declare field 11.
            val wire = com.google.protobuf.UnknownFieldSet.parseFrom(config.toByteArray())
            val ui = Media.UiConfig.parseFrom(wire.getField(11).lengthDelimitedList.single())
            assertEquals(listOf(Media.UiConfig.UiElement.UI_ELEMENT_NATIVE_UI_AFFORDANCE), ui.nativeUiElementsList)
            assertEquals(config.marginWidth, ui.margins.left + ui.margins.right)
            assertEquals(config.marginHeight, ui.margins.top + ui.margins.bottom)
        }
    }

    @Test
    fun `the microphone records 16 kHz mono, and music leaves Android Auto only when sent by Bluetooth`() {
        val mic = discovery().service(Channel.ID_MIC).mediaSourceService.audioConfig
        assertEquals(16000, mic.sampleRate)
        assertEquals(1, mic.numberOfChannels)
        assertEquals(Media.AudioStreamType.MEDIA, discovery().service(Channel.ID_AUD).mediaSinkService.audioType)
        settings.musicViaBluetooth = true
        assertFalse(discovery().servicesList.any { it.id == Channel.ID_AUD })
    }

    @Test
    fun `the car's Bluetooth address is given for pairing with A2DP and HFP`() {
        val bluetooth = discovery().service(Channel.ID_BTH).bluetoothService
        assertEquals("00:11:22:33:44:55", bluetooth.carAddress)
        assertEquals(listOf(Control.BluetoothPairingMethod.A2DP, Control.BluetoothPairingMethod.HFP), bluetooth.supportedPairingMethodsList)
    }

    @Test
    fun `turn-by-turn comes as image codes, once a second at most`() {
        val navigation = discovery().service(Channel.ID_NAV).navigationStatusService
        assertEquals(Control.Service.NavigationStatusService.ClusterType.ImageCodesOnly, navigation.type)
        assertEquals(1000, navigation.minimumIntervalMs)
    }

    @Test
    fun `an MG4 with the steering wheel on the left, or on the right when set`() {
        val response = discovery()
        assertEquals("MG", response.make)
        assertEquals("MG4", response.model)
        assertEquals("2023", response.year)
        assertEquals("MG4", response.displayName)
        assertEquals(Control.DriverPosition.DRIVER_POSITION_LEFT, response.driverPosition)
        settings.rightHandDrive = true
        assertEquals(Control.DriverPosition.DRIVER_POSITION_RIGHT, discovery().driverPosition)
    }
}
