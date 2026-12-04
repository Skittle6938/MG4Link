package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #91: a stored crash report is shown once, not at every opening of MG4Link. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class CrashReportNoticeTest {

    private fun report(time: String, version: String = "2.2.8-beta28") =
        "DiAuto-MG4 crash report\ntime    : $time\nthread  : main\nversion : $version\n\n-- Stack trace --\njava.lang.IllegalStateException: boom"

    @Test fun `a report is told from another by its time`() {
        assertEquals("2026-12-04 18:36:06.564", CrashReportNotice.id(report("2026-12-04 18:36:06.564")))
        assertTrue(CrashReportNotice.isNew(report("2026-12-04 18:36:06.564"), null))
        assertFalse(CrashReportNotice.isNew(report("2026-12-04 18:36:06.564"), "2026-12-04 18:36:06.564"))
        assertTrue(CrashReportNotice.isNew(report("2026-12-05 08:00:00.000"), "2026-12-04 18:36:06.564"))
        assertFalse(CrashReportNotice.isNew(null, null))
    }

    @Test fun `a report without a time is told by its content`() {
        assertEquals(CrashReportNotice.id("no header at all"), CrashReportNotice.id("no header at all"))
        assertTrue(CrashReportNotice.isNew("another text", CrashReportNotice.id("no header at all")))
    }

    @Test fun `shown at the first opening only, and again for a new crash`() {
        val app = RuntimeEnvironment.getApplication()
        val first = report("2026-12-04 18:36:06.564")
        assertTrue(CrashReportNotice.takeIfNew(app, first))
        // The same report at the next openings, even after an update: not shown again.
        assertFalse(CrashReportNotice.takeIfNew(app, first))
        assertFalse(CrashReportNotice.takeIfNew(app, first))
        assertFalse(CrashReportNotice.takeIfNew(app, null))
        assertTrue(CrashReportNotice.takeIfNew(app, report("2026-12-05 08:00:00.000", "2.2.8-beta32")))
    }
}
