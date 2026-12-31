package com.mg4play.carplay.protocol.network

import com.mg4play.carplay.protocol.network.Mg4WifiChannelPicker.ChannelObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Mg4WifiChannelPickerTest {

    @Test
    fun `empty or all-stale scans return null`() {
        assertNull(Mg4WifiChannelPicker.pickLeastBusyChannel(emptyList()))

        val stale = listOf(
            ChannelObservation(frequencyMhz = 5180, levelDbm = -50, ageMs = Mg4WifiChannelPicker.MAX_SCAN_AGE_MS + 1L),
            ChannelObservation(frequencyMhz = 2437, levelDbm = -60, ageMs = Mg4WifiChannelPicker.MAX_SCAN_AGE_MS + 60_000L),
        )
        assertNull(Mg4WifiChannelPicker.pickLeastBusyChannel(stale))
    }

    @Test
    fun `freshness boundary accepts exact max age and ignores older entries`() {
        val mixed = listOf(
            // Stale strong AP on ch 36 must be ignored
            ChannelObservation(frequencyMhz = 5180, levelDbm = -40, ageMs = Mg4WifiChannelPicker.MAX_SCAN_AGE_MS + 1L),
            // Fresh AP right at boundary on ch 40
            ChannelObservation(frequencyMhz = 5200, levelDbm = -60, ageMs = Mg4WifiChannelPicker.MAX_SCAN_AGE_MS),
        )
        assertEquals(36, Mg4WifiChannelPicker.pickLeastBusyChannel(mixed))
    }

    @Test
    fun `fresh out-of-band scan picks channel 36 when UNII-1 is clear`() {
        val outOfBand = listOf(
            ChannelObservation(frequencyMhz = 2412, levelDbm = -45),
            ChannelObservation(frequencyMhz = 2437, levelDbm = -50),
            ChannelObservation(frequencyMhz = 5745, levelDbm = -55),
        )
        assertEquals(36, Mg4WifiChannelPicker.pickLeastBusyChannel(outOfBand))
    }

    @Test
    fun `20 MHz occupancy picks least-busy channel`() {
        assertEquals(listOf(36), Mg4WifiChannelPicker.occupiedChannels(5180, Mg4WifiChannelPicker.WIDTH_20MHZ))
        assertEquals(listOf(44), Mg4WifiChannelPicker.occupiedChannels(5220, Mg4WifiChannelPicker.WIDTH_20MHZ))

        val entries = listOf(
            ChannelObservation(5180, -60, Mg4WifiChannelPicker.WIDTH_20MHZ), // ch 36
            ChannelObservation(5200, -60, Mg4WifiChannelPicker.WIDTH_20MHZ), // ch 40
            ChannelObservation(5220, -60, Mg4WifiChannelPicker.WIDTH_20MHZ), // ch 44
        )
        assertEquals(48, Mg4WifiChannelPicker.pickLeastBusyChannel(entries))
    }

    @Test
    fun `40 MHz occupancy spans aligned 36-40 and 44-48 blocks`() {
        assertEquals(listOf(36, 40), Mg4WifiChannelPicker.occupiedChannels(5180, Mg4WifiChannelPicker.WIDTH_40MHZ))
        assertEquals(listOf(36, 40), Mg4WifiChannelPicker.occupiedChannels(5200, Mg4WifiChannelPicker.WIDTH_40MHZ))
        assertEquals(listOf(44, 48), Mg4WifiChannelPicker.occupiedChannels(5220, Mg4WifiChannelPicker.WIDTH_40MHZ))
        assertEquals(listOf(44, 48), Mg4WifiChannelPicker.occupiedChannels(5240, Mg4WifiChannelPicker.WIDTH_40MHZ))

        // Single 40 MHz AP on primary ch 36 fills both 36 and 40 -> ch 44 wins
        assertEquals(
            44,
            Mg4WifiChannelPicker.pickLeastBusyChannel(
                listOf(ChannelObservation(5180, -55, Mg4WifiChannelPicker.WIDTH_40MHZ)),
            ),
        )
        // Single 40 MHz AP on primary ch 40 also fills both 36 and 40 -> ch 44 wins
        assertEquals(
            44,
            Mg4WifiChannelPicker.pickLeastBusyChannel(
                listOf(ChannelObservation(5200, -55, Mg4WifiChannelPicker.WIDTH_40MHZ)),
            ),
        )
        // Single 40 MHz AP on primary ch 48 fills 44 and 48 -> ch 36 wins
        assertEquals(
            36,
            Mg4WifiChannelPicker.pickLeastBusyChannel(
                listOf(ChannelObservation(5240, -55, Mg4WifiChannelPicker.WIDTH_40MHZ)),
            ),
        )
    }

    @Test
    fun `80 MHz occupancy spans entire 36-48 block equally`() {
        for (freq in listOf(5180, 5200, 5220, 5240)) {
            assertEquals(
                listOf(36, 40, 44, 48),
                Mg4WifiChannelPicker.occupiedChannels(freq, Mg4WifiChannelPicker.WIDTH_80MHZ),
            )
        }

        // One 80 MHz AP loads 36..48 equally; extra 20 MHz APs on 36/40/48 leave ch 44 least busy
        val entries = listOf(
            ChannelObservation(5180, -55, Mg4WifiChannelPicker.WIDTH_80MHZ),
            ChannelObservation(5180, -75, Mg4WifiChannelPicker.WIDTH_20MHZ),
            ChannelObservation(5200, -75, Mg4WifiChannelPicker.WIDTH_20MHZ),
            ChannelObservation(5240, -75, Mg4WifiChannelPicker.WIDTH_20MHZ),
        )
        assertEquals(44, Mg4WifiChannelPicker.pickLeastBusyChannel(entries))
    }

    @Test
    fun `160 MHz and 80+80 MHz occupancy span 36-64 block and score UNII-1 channels`() {
        val expected = listOf(36, 40, 44, 48, 52, 56, 60, 64)
        assertEquals(expected, Mg4WifiChannelPicker.occupiedChannels(5180, Mg4WifiChannelPicker.WIDTH_160MHZ))
        assertEquals(expected, Mg4WifiChannelPicker.occupiedChannels(5240, Mg4WifiChannelPicker.WIDTH_80MHZ_PLUS_MHZ))

        val scores = Mg4WifiChannelPicker.scoreChannels(
            listOf(ChannelObservation(5200, -50, Mg4WifiChannelPicker.WIDTH_160MHZ)),
        )!!
        assertEquals(mapOf(36 to 5.0, 40 to 5.0, 44 to 5.0, 48 to 5.0), scores)
    }

    @Test
    fun `RSSI weighting favors distant weak APs over strong nearby AP and clamps bounds`() {
        assertEquals(0.5, Mg4WifiChannelPicker.weightForRssi(-110), 1e-9)
        assertEquals(1.0, Mg4WifiChannelPicker.weightForRssi(-90), 1e-9)
        assertEquals(5.0, Mg4WifiChannelPicker.weightForRssi(-50), 1e-9)
        assertEquals(6.0, Mg4WifiChannelPicker.weightForRssi(-40), 1e-9)
        assertEquals(6.0, Mg4WifiChannelPicker.weightForRssi(-20), 1e-9)

        val entries = listOf(
            // Ch 36: single very strong nearby AP (-50 dBm -> weight 5.0)
            ChannelObservation(5180, -50, Mg4WifiChannelPicker.WIDTH_20MHZ),
            // Ch 40: two weak distant APs (-90 dBm -> 1.0 + 1.0 = 2.0)
            ChannelObservation(5200, -90, Mg4WifiChannelPicker.WIDTH_20MHZ),
            ChannelObservation(5200, -90, Mg4WifiChannelPicker.WIDTH_20MHZ),
            // Ch 44: two medium APs (-70 dBm -> 3.0 + 3.0 = 6.0)
            ChannelObservation(5220, -70, Mg4WifiChannelPicker.WIDTH_20MHZ),
            ChannelObservation(5220, -70, Mg4WifiChannelPicker.WIDTH_20MHZ),
            // Ch 48: one maxed-out AP (-20 dBm -> clamped to 6.0)
            ChannelObservation(5240, -20, Mg4WifiChannelPicker.WIDTH_20MHZ),
        )
        assertEquals(40, Mg4WifiChannelPicker.pickLeastBusyChannel(entries))
    }

    @Test
    fun `ties always keep the lower channel`() {
        // Equal load on 36 and 44; 40 and 48 tie at 0.0 -> 40 wins
        val entries = listOf(
            ChannelObservation(5180, -60, Mg4WifiChannelPicker.WIDTH_20MHZ),
            ChannelObservation(5220, -60, Mg4WifiChannelPicker.WIDTH_20MHZ),
        )
        assertEquals(40, Mg4WifiChannelPicker.pickLeastBusyChannel(entries))

        // All four tied on an 80 MHz AP -> 36 wins
        val allTied = listOf(ChannelObservation(5240, -60, Mg4WifiChannelPicker.WIDTH_80MHZ))
        assertEquals(36, Mg4WifiChannelPicker.pickLeastBusyChannel(allTied))
    }

    @Test
    fun `empty candidate channel list returns null`() {
        val entries = listOf(ChannelObservation(5180, -60))
        assertNull(Mg4WifiChannelPicker.pickLeastBusyChannel(entries, emptyList()))
    }
}
