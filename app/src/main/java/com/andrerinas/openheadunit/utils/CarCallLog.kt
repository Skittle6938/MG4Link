package com.andrerinas.openheadunit.utils

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock

/**
 * What the car's own call service does when a call comes in (#83), copied into MG4Link's log.
 *
 * On some firmwares the car shows its own call banner over Android Auto's. Whether it does is
 * decided in the car's call service, and its reasons are only in its own log lines, which a log
 * exported later cannot show: they are gone from the system's buffer by then. At each call the
 * lines of the car's call and Android Auto relay processes are copied here, a few seconds after
 * the call starts. Numbers, names and addresses are taken out: these logs are posted publicly.
 * Only while log recording is on (Settings > About), like the rest of the log.
 */
object CarCallLog {
    /** At most one copy in this time: a call sends several events. */
    private const val MIN_INTERVAL_MS = 15_000L
    /** The car's call service needs a moment to decide and log. */
    private const val SETTLE_MS = 3_000L
    private const val BUFFER_LINES = 4_000
    private const val KEPT_LINES = 120
    private const val LINE_LENGTH = 300

    /** Parts of the names of the processes whose lines are copied: the call service, the phone app, the relay. */
    private val PROCESSES = listOf("btcall", "btphone", "allgo.rui")

    @Volatile private var lastAtMs = 0L

    fun onCallEvent(context: Context, what: String) {
        val app = context.applicationContext
        if (!Settings(app).exporterCaptureEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (lastAtMs != 0L && now - lastAtMs < MIN_INTERVAL_MS) return
        lastAtMs = now
        Thread({
            try {
                Thread.sleep(SETTLE_MS)
                copy(app, what)
            } catch (e: Exception) {
                AppLog.w("CarCallLog: not copied (${e.javaClass.simpleName}: ${e.message})")
            }
        }, "car-call-log").start()
    }

    private fun copy(context: Context, what: String) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val processes = manager.runningAppProcesses.orEmpty()
            .filter { process -> PROCESSES.any { process.processName.contains(it, ignoreCase = true) } }
            .associate { it.pid to it.processName }
        if (processes.isEmpty()) {
            AppLog.i("[CarCall] $what: none of the car's call processes is running")
            return
        }
        val logcat = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime", "-t", BUFFER_LINES.toString()))
        val lines = logcat.inputStream.bufferedReader().readLines()
        logcat.waitFor()
        val kept = select(lines, processes.keys, KEPT_LINES)
        AppLog.i("[CarCall] $what: ${kept.size} lines from ${processes.values.sorted().joinToString()}")
        kept.forEach { AppLog.i("[CarCall] $it") }
    }

    /**
     * The last [limit] lines written by one of [pids], as "time level tag: text", without numbers,
     * names or addresses.
     */
    internal fun select(lines: List<String>, pids: Set<Int>, limit: Int): List<String> =
        lines.filter { pidOf(it) in pids }.takeLast(limit).map { line ->
            val parts = threadtime.find(line)?.groupValues
            if (parts == null) redact(line) else parts[1] + " " + parts[3] + " " + redact(parts[4])
        }

    /** The process id of a `logcat -v threadtime` line ("11-29 15:26:02.315  1234  5678 I Tag: text"). */
    internal fun pidOf(line: String): Int? = threadtime.find(line)?.groupValues?.get(2)?.toIntOrNull()

    internal fun redact(line: String): String {
        val safe = DiagnosticReportRedactor.redact(line, "", "") ?: return "[line with a secret left out]"
        return safe.replace(labelled) { it.groupValues[1] + "…" }.replace(digits, "…").take(LINE_LENGTH)
    }

    /** Groups: 1 time, 2 process id, 3 level, 4 tag and text. */
    private val threadtime = Regex("""^\d\d-\d\d (\d\d:\d\d:\d\d\.\d+)\s+(\d+)\s+\d+\s+(\w)\s+(.*)$""")
    /** A value announced as a number, a name, a caller or a contact, in "key=value" or "key: value". */
    private val labelled = Regex("""(?i)((?:number|name|caller|contact)\w*\s*[=:]\s*)[^,;\]\)}]+""")
    /** Anything that looks like a phone number. */
    private val digits = Regex("""\+?\d[\d ]{6,}\d""")
}
