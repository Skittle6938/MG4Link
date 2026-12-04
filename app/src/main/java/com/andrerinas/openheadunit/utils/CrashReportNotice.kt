package com.andrerinas.openheadunit.utils

import android.content.Context

/**
 * Shows a stored crash report once (#91). Its dialog came back at every opening of MG4Link until
 * "Clear" was touched, so after an update that had fixed the crash it still read as a new one.
 * The report itself stays, and goes into the log at each start, until it is cleared or replaced.
 */
object CrashReportNotice {
    private const val PREFS = "crash-report-notice"
    private const val KEY_SHOWN = "shown"

    /** What tells one report from another: its time line, or failing that its content. */
    fun id(report: String): String =
        report.lineSequence().firstOrNull { it.trimStart().startsWith("time") }
            ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }
            ?: report.hashCode().toString()

    /** Whether [report] is another one than the report already shown. */
    fun isNew(report: String?, shownId: String?): Boolean = report != null && id(report) != shownId

    /** True the first time [report] is seen; it is then remembered as shown. */
    fun takeIfNew(context: Context, report: String?): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (report == null || !isNew(report, prefs.getString(KEY_SHOWN, null))) return false
        prefs.edit().putString(KEY_SHOWN, id(report)).apply()
        return true
    }
}
