package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.oneOf
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/**
 * #91 as a property: a stored crash report came back at every opening of MG4Link until "Clear" was
 * touched. Over any run of openings, crashes and updates, each report is shown exactly once.
 */
class CrashReportNoticePropertyTest {

    private fun report(time: String, version: String) =
        "MG4Link crash report\ntime    : $time\nthread  : main\nversion : $version\n\n-- Stack trace --\njava.lang.IllegalStateException: boom"

    /** What happens between two openings: nothing, a new crash, an update, or the report cleared. */
    private enum class Event { NOTHING, CRASH, UPDATE, CLEARED }

    @Test fun `over any run of openings each crash report is shown once`() {
        val gen = { r: Random -> List(r.intIn(1..40)) { r.oneOf(Event.values().toList()) } }
        forAll(gen, cases = 3_000) { events ->
            var stored: String? = null
            var shownId: String? = null
            var version = 1
            var crashes = 0
            var shown = 0
            var clock = 0L
            for (event in events) {
                when (event) {
                    Event.NOTHING -> Unit
                    Event.CRASH -> {
                        clock += 1 + clock % 7
                        stored = report("2026-12-08 21:%02d:%02d.%03d".format(clock / 3600 % 60, clock / 60 % 60, clock % 1000), "2.3.$version")
                        crashes++
                    }
                    Event.UPDATE -> version++
                    Event.CLEARED -> stored = null
                }
                // An opening of MG4Link: what takeIfNew does, without the preferences.
                if (CrashReportNotice.isNew(stored, shownId)) {
                    shown++
                    shownId = CrashReportNotice.id(stored!!)
                }
            }
            assertEquals(crashes, shown)
        }
    }

    @Test fun `any text gives an id, the same each time`() {
        val alphabet = "time: \nabc0123:-.".toList()
        forAll({ r -> String(CharArray(r.intIn(0..60)) { r.oneOf(alphabet) }) }) { text ->
            assertEquals(CrashReportNotice.id(text), CrashReportNotice.id(text))
        }
    }
}
