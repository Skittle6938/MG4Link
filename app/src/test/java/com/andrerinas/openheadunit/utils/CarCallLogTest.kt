package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #83: the car's call service lines copied at a call, and what is taken out of them. */
class CarCallLogTest {

    private val lines = listOf(
        "11-29 15:26:01.900  2100  2150 I BtCall_Service: onCallChanged state=4",
        "11-29 15:26:01.950  3865  3900 D rui     : onScreenStarted",
        "11-29 15:26:02.010   999  1001 I SomethingElse: unrelated",
        "11-29 15:26:02.315  2100  2150 I BtCall_CpaaManager: isAndroidAutoConnected=false, show BtCallActivity",
        "--------- beginning of main",
    )

    @Test fun `the process id of a threadtime line`() {
        assertEquals(2100, CarCallLog.pidOf(lines[0]))
        assertEquals(999, CarCallLog.pidOf(lines[2]))
        assertNull(CarCallLog.pidOf(lines[4]))
        assertNull(CarCallLog.pidOf(""))
    }

    @Test fun `only the lines of the car's call processes are kept, with their time, level and tag`() {
        val kept = CarCallLog.select(lines, setOf(2100, 3865), 10)
        assertEquals(listOf(
            "15:26:01.900 I BtCall_Service: onCallChanged state=4",
            "15:26:01.950 D rui     : onScreenStarted",
            "15:26:02.315 I BtCall_CpaaManager: isAndroidAutoConnected=false, show BtCallActivity",
        ), kept)
    }

    @Test fun `only the last lines when there are many`() {
        val many = (1..50).map { "11-29 15:26:%02d.000  2100  2150 I BtCall: line $it".format(it) }
        val kept = CarCallLog.select(many, setOf(2100), 5)
        assertEquals(5, kept.size)
        assertTrue(kept.last().endsWith("line 50"))
    }

    /** These logs are posted publicly. */
    @Test fun `numbers, names and addresses are taken out`() {
        val redacted = CarCallLog.redact("BtCall: incoming number=+33 6 12 34 56 78, name=Jean Dupont, device AA:BB:CC:DD:EE:FF state=4")
        assertFalse(redacted, redacted.contains("12 34"))
        assertFalse(redacted, redacted.contains("Jean"))
        assertFalse(redacted, redacted.contains("AA:BB:CC"))
        assertTrue(redacted, redacted.contains("state=4"))
        val other = CarCallLog.redact("CpaaManager: callerName: Marie Curie; phoneNumber: 0612345678 ringing")
        assertFalse(other, other.contains("Marie"))
        assertFalse(other, other.contains("0612345678"))
        assertTrue(other, other.contains("CpaaManager"))
    }

    @Test fun `a bare phone number in a line is taken out too`() {
        val redacted = CarCallLog.redact("HFP: +CLIP: \"0033612345678\",145")
        assertFalse(redacted, redacted.contains("612345678"))
    }

    @Test fun `the time and the short figures of a line stay readable`() {
        val kept = CarCallLog.select(listOf("11-29 15:26:02.315  2100  2150 I BtCall: state 4 -> 0 in 1200 ms"), setOf(2100), 5).single()
        assertEquals("15:26:02.315 I BtCall: state 4 -> 0 in 1200 ms", kept)
    }
}
