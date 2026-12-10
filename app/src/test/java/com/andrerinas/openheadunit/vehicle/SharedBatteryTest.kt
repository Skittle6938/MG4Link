package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.vehicle.SharedBattery.Action
import com.andrerinas.openheadunit.vehicle.SharedBattery.Key
import com.andrerinas.openheadunit.vehicle.SharedBattery.Value
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The battery value shared with MG4 Dash: its format and who writes what (shared plan, 10 Dec 2026). */
class SharedBatteryTest {

    private fun present(raw: String) = SharedBattery.parse(raw) as Key.Present

    @Test fun theKeyNameIsTheContract() {
        assertEquals("mg4_battery", Mg4DashContract.GLOBAL_BATTERY)
    }

    /** The reading table of the shared plan, the same in both apps. */
    @Test fun readingTable() {
        assertEquals(Key.Present(Value(64, false, "dash")), SharedBattery.parse("64;auto;dash"))
        assertEquals(Key.Present(Value(77, true, "link")), SharedBattery.parse("77;manual;link"))
        assertEquals(Key.Present(Value(51, true, "dash", old = true)), SharedBattery.parse("51;manual;dash;old"))
        assertEquals(Key.Present(Value(64, false, "dash")), SharedBattery.parse(" 64 ; Auto ; DASH "))
        assertEquals(Key.Present(Value(64, false, "dash")), SharedBattery.parse("64;auto;dash;v2"))
        for (raw in listOf(null, "", "   ")) assertEquals(raw, Key.Absent, SharedBattery.parse(raw))
        for (raw in listOf("64", "64;auto", "60;auto;dash", "64;oui;dash", "64;auto;radio")) {
            assertEquals(raw, Key.Unreadable, SharedBattery.parse(raw))
        }
    }

    @Test fun strictWriting() {
        for (raw in listOf("64;auto;dash", "77;manual;link", "51;manual;dash;old")) {
            assertEquals(raw, present(raw).value.format())
        }
        assertEquals("64;auto;dash", present(" 64 ; Auto ; DASH ").value.format())
    }

    @Test fun aDetectionWritesOnlyWhenTheKeyIsAbsent() {
        assertEquals(Value(77, false, "link"), SharedBattery.onDetected(Key.Absent, 77))
        assertNull(SharedBattery.onDetected(present("64;auto;dash"), 77))
        assertNull(SharedBattery.onDetected(present("64;manual;dash"), 77))
        assertNull(SharedBattery.onDetected(Key.Unreadable, 77))
    }

    @Test fun aChoiceByHandAlwaysWrites() {
        assertEquals(Value(51, true, "link"), SharedBattery.onManual(51))
    }

    @Test fun anOldChoiceReplacesOnlyAbsentOrDetected() {
        assertEquals(Value(64, true, "link", old = true), SharedBattery.onOldChoice(Key.Absent, 64))
        assertEquals(Value(64, true, "link", old = true), SharedBattery.onOldChoice(present("51;auto;dash"), 64))
        assertNull(SharedBattery.onOldChoice(present("77;manual;dash"), 64))
        assertNull(SharedBattery.onOldChoice(present("77;manual;dash;old"), 64))
        assertNull(SharedBattery.onOldChoice(Key.Unreadable, 64))
    }

    @Test fun backToAutoDeletesOnlyAChoiceByHand() {
        assertTrue(SharedBattery.autoDeletes(present("64;manual;dash")))
        assertTrue(SharedBattery.autoDeletes(present("64;manual;link;old")))
        assertFalse(SharedBattery.autoDeletes(present("64;auto;dash")))
        assertFalse(SharedBattery.autoDeletes(Key.Absent))
        assertFalse(SharedBattery.autoDeletes(Key.Unreadable))
    }

    @Test fun linkDetectsAloneOrAfterThreeStartsWithoutAKey() {
        assertTrue(SharedBattery.shouldDetect(false, Key.Absent, hasCopy = false, ownChoice = false, dashInstalled = false, starts = 0))
        assertFalse(SharedBattery.shouldDetect(false, Key.Absent, false, false, dashInstalled = true, starts = 2))
        assertTrue(SharedBattery.shouldDetect(false, Key.Absent, false, false, dashInstalled = true, starts = 3))
        assertFalse(SharedBattery.shouldDetect(false, present("64;auto;dash"), false, false, false, 5))
        assertFalse(SharedBattery.shouldDetect(false, Key.Unreadable, false, false, false, 5))
        assertFalse(SharedBattery.shouldDetect(false, Key.Absent, hasCopy = true, ownChoice = false, dashInstalled = false, starts = 5))
        assertFalse(SharedBattery.shouldDetect(false, Key.Absent, hasCopy = false, ownChoice = true, dashInstalled = false, starts = 5))
        assertFalse(SharedBattery.shouldDetect(done = true, Key.Absent, false, false, false, 5))
    }

    @Test fun followingTheKey() {
        val copy = Value(64, false, "dash")
        assertEquals(Action.TAKE_MANUAL, SharedBattery.onKeyRead(present("77;manual;dash"), null))
        assertEquals(Action.DROP_OWN_CHOICE, SharedBattery.onKeyRead(present("77;auto;dash"), null))
        assertEquals(Action.RESET, SharedBattery.onKeyRead(Key.Absent, copy))
        assertEquals(Action.NONE, SharedBattery.onKeyRead(Key.Absent, null))
        assertEquals(Action.NONE, SharedBattery.onKeyRead(Key.Unreadable, copy))
    }

    @Test fun anUnreadableKeyKeepsTheCopy() {
        val copy = Value(77, false, "dash")
        assertEquals(77, SharedBattery.packFrom(Key.Unreadable, copy))
        assertNull(SharedBattery.packFrom(Key.Unreadable, null))
        assertNull(SharedBattery.packFrom(Key.Absent, copy))
        assertEquals(51, SharedBattery.packFrom(present("51;manual;link"), copy))
    }

    @Test fun nmcSeenNeverLeavesA51() {
        assertEquals(64, SharedBattery.interimPack(51, nmcSeen = true))
        assertEquals(51, SharedBattery.interimPack(51, nmcSeen = false))
        assertEquals(77, SharedBattery.interimPack(77, nmcSeen = true))
    }

    @Test fun versionsAndPacks() {
        assertEquals(51, SharedBattery.packOf(Mg4Variant.STANDARD))
        assertEquals(64, SharedBattery.packOf(Mg4Variant.LONG_RANGE))
        assertEquals(64, SharedBattery.packOf(Mg4Variant.COMFORT))
        assertEquals(77, SharedBattery.packOf(Mg4Variant.EXTENDED_RANGE))
        assertEquals(Mg4Variant.LONG_RANGE, SharedBattery.variantOf(64, "auto"))
        assertEquals(Mg4Variant.COMFORT, SharedBattery.variantOf(64, "comfort"))
        assertEquals(Mg4Variant.STANDARD, SharedBattery.variantOf(51, "comfort"))
        assertEquals(Mg4Variant.EXTENDED_RANGE, SharedBattery.variantOf(77, "long_range"))
    }

    @Test fun theSharedPackGoesBeforeTheCarAndAfterAManualCapacity() {
        val shared = BatteryCapacityResolver.resolve(null, null, carKwh = 64f, mg4Dash = null, sharedPack = 77)
        assertEquals(72.5f, shared.netKwh, 0.01f)
        val manual = BatteryCapacityResolver.resolve(58f, null, carKwh = null, mg4Dash = null, sharedPack = 77)
        assertEquals(58f, manual.netKwh, 0.01f)
    }

    @Test fun nmcSeenOverridesA51FromTheTypeCode() {
        val lfp = BatteryCapacityResolver.resolve(null, null, null, null, carTypeCode = 16)
        assertEquals(49f, lfp.netKwh, 0.01f)
        val nmc = BatteryCapacityResolver.resolve(null, null, null, null, carTypeCode = 16, nmcSeen = true)
        assertEquals(61f, nmc.netKwh, 0.01f)
    }
}
