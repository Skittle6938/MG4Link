package com.mg4play.carplay.logging

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.UserManager
import android.os.storage.StorageManager
import android.util.Log
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.BuildConfig
import com.mg4play.carplay.settings.Mg4PlaySettings
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight persistent diagnostic log + USB/Downloads exporter for MG4Play testers.
 *
 * - Keeps a bounded in-memory ring buffer + rotating file under external Downloads
 *   (`MG4PlayLogs/MG4Play_Log_*.txt`, falling back to `filesDir/MG4PlayLogs`).
 * - Redacts sensitive fields (Wi-Fi passphrases, personal phone names, MFi serials, MAC addresses)
 *   before writing to Logcat, memory, disk, or exported files.
 * - Uses `WRITE_MEDIA_STORAGE` (car flavor) / `WRITE_EXTERNAL_STORAGE` (maxSdkVersion 28) to
 *   export diagnostic logs to plugged-in USB flash drives on Android 9 head units.
 */
object Mg4PlayLog {

    const val LOG_DIR_NAME = "MG4PlayLogs"
    const val LOG_FILE_PREFIX = "MG4Play_Log_"
    private const val LOG_FILE_SUFFIX = ".txt"

    const val MAX_MEMORY_LINES = 600
    const val MAX_LOG_FILES = 8
    const val MAX_SINGLE_FILE_BYTES = 2L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 8L * 1024 * 1024
    private const val MAX_EXPORT_PERSISTENT_BYTES = 1536 * 1024
    internal const val MAX_EXPORT_LOGCAT_LINES = 2000
    private const val DEFAULT_LOGCAT_TIMEOUT_MS = 4_000L
    private const val WRITER_FLUSH_TIMEOUT_MS = 1_500L

    enum class Destination { USB, DOWNLOADS, INTERNAL }

    data class ExportResult(
        val ok: Boolean,
        val destination: Destination? = null,
        val path: String = "",
        val bytesWritten: Long = 0L,
        val error: String? = null,
    )

    private val memoryLock = Any()
    private val fileLock = Any()
    private val memoryLines = ArrayDeque<String>(MAX_MEMORY_LINES)
    private val initialized = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4play-log-writer").apply { isDaemon = true }
    }

    private val lineDateFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val fileDateFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentLogFile: File? = null

    @Volatile
    private var activeLogDir: File? = null

    // Privacy redaction patterns (compiled once):
    // 1) Quoted or unquoted secret key-value / JSON pairs: "passphrase": "abc", psk=abc
    private val RE_SECRET_KV = Regex(
        """(?i)(["']?)\b(passphrase|password|psk|preSharedKey|wifiKey|serial|certSerial|serialId|mSerialId|serialNumber|mSerialNumber)\b\1(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;}\]\r\n]+)""",
    )
    // 2) Device/phone names (may contain spaces when unquoted, e.g. phoneName=Alice iPhone, ...)
    private val RE_NAME_KV = Regex(
        """(?i)(["']?)\b(phoneName|deviceName|peerName)\b\1(\s*[:=]\s*)("[^"]*"|'[^']*'|[^,;}\]\r\n]+)""",
    )
    // 3) Colon- or hyphen-separated MAC addresses
    private val RE_MAC = Regex("""(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b""")
    // 4) Android UsbHostManager slash-delimited descriptors: mfg/product/ver/serial .../SERIAL
    //    Uses [^/\r\n,;\]]* per slash field so trailing "hasAudio/HID/Storage: ..." stays intact.
    private val RE_USB_MFG_SERIAL = Regex(
        """(?i)\b(mfg/product/ver/serial\s+)([^/\r\n,;\]]*/[^/\r\n,;\]]*/[^/\r\n,;\]]*/[^\s,;}\]\r\n]+|\S+)""",
    )
    // 5) Inline hardware/USB serial suffixes such as _SN:7895E366
    private val RE_UNDERSCORE_SN = Regex("""(?i)(_SN:)([A-Za-z0-9]+)""")
    // 6) MirroringControlService_ signed decimal Bluetooth MAC byte dumps (e.g. mAccBluetoothMac[i] : -60)
    private val RE_ACC_BT_MAC_BYTE = Regex("""(?i)\b(mAccBluetoothMac\[[^\]]+\]\s*:\s*)-?\d+""")

    internal val LOGCAT_TAG_FILTER = Regex(
        """(?i)\b(MG4Play|CarPlay|AirPlay|Iap2|Mfi|AllGo|RemoteUI|MG4L\.(AaTile|Media|Dock|Shortcuts|Bars|Car|Boot)\b|UsbCarPlay|UsbHAL|ConnectionHandler|MirroringControl|UsbHostManager|setiface|AndroidRuntime|FATAL EXCEPTION)""",
    )

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!initialized.compareAndSet(false, true)) return
        installCrashHandler()
        writer.execute {
            runCatching {
                ensureFileOpenLocked(ctx)
            }
        }
    }

    fun i(tag: String, message: String) {
        val clean = redact(message)
        runCatching { Log.i(tag, clean) }
        recordRedacted("I", tag, clean)
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        val clean = redact(message)
        val suffix = error?.let { " (${it.javaClass.simpleName}: ${redact(it.message.orEmpty())})" }.orEmpty()
        runCatching { Log.w(tag, "$clean$suffix") }
        recordRedacted("W", tag, "$clean$suffix")
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        val clean = redact(message)
        val suffix = error?.let { " (${it.javaClass.simpleName}: ${redact(it.message.orEmpty())})" }.orEmpty()
        runCatching { Log.e(tag, "$clean$suffix") }
        recordRedacted("E", tag, "$clean$suffix")
    }

    /** Records a diagnostic message in memory and in the rotating log file without duplicating to Logcat. */
    fun record(level: String, tag: String, message: String) {
        recordRedacted(level, tag, redact(message))
    }

    private fun recordRedacted(level: String, tag: String, cleanMessage: String) {
        val line = "${formatTimestamp()} $level/$tag: $cleanMessage"
        synchronized(memoryLock) {
            if (memoryLines.size >= MAX_MEMORY_LINES) {
                memoryLines.removeFirst()
            }
            memoryLines.addLast(line)
        }
        val ctx = appContext ?: return
        writer.execute {
            runCatching {
                synchronized(fileLock) {
                    val file = currentLogFile ?: ensureFileOpenLocked(ctx) ?: return@synchronized
                    appendLineToFileLocked(file, line)
                }
            }
        }
    }

    /** Removes secrets and personal identifiers before writing to Logcat, memory, disk, or export. */
    fun redact(input: String): String {
        var out = RE_SECRET_KV.replace(input) { m ->
            val q = m.groupValues[1]
            "$q${m.groupValues[2]}$q${m.groupValues[3]}<redacted>"
        }
        out = RE_NAME_KV.replace(out) { m ->
            val q = m.groupValues[1]
            "$q${m.groupValues[2]}$q${m.groupValues[3]}<redacted>"
        }
        out = RE_USB_MFG_SERIAL.replace(out) { m ->
            "${m.groupValues[1]}<redacted>"
        }
        out = RE_UNDERSCORE_SN.replace(out) { m ->
            "${m.groupValues[1]}<redacted>"
        }
        out = RE_ACC_BT_MAC_BYTE.replace(out) { m ->
            "${m.groupValues[1]}<redacted>"
        }
        out = RE_MAC.replace(out, "<mac>")
        return out
    }

    /** Returns a copy of recent in-memory log lines (already redacted). */
    fun snapshotMemoryLines(): List<String> = synchronized(memoryLock) {
        memoryLines.toList()
    }

    /**
     * Rotates log files in [dir] so at most `maxFiles - 1` existing files remain (reserving 1 slot
     * for the next file to be created) and total bytes do not exceed [maxTotalBytes].
     */
    fun rotateLogs(
        dir: File,
        maxFiles: Int = MAX_LOG_FILES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
    ) {
        val files = dir.listFiles { _, name ->
            name.startsWith(LOG_FILE_PREFIX) && name.endsWith(LOG_FILE_SUFFIX)
        }?.sortedBy { it.lastModified() }?.toMutableList() ?: return

        while (files.size >= maxFiles && files.isNotEmpty()) {
            runCatching { files.removeAt(0).delete() }
        }

        var total = files.sumOf { it.length() }
        while (total > maxTotalBytes && files.isNotEmpty()) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            runCatching { oldest.delete() }
        }
    }

    /** Exports diagnostic logs to a plugged-in USB key if writable, else Downloads / internal storage. */
    fun exportLog(
        context: Context,
        extraState: String = "",
        usbRootsOverride: List<File>? = null,
        downloadsDirOverride: File? = null,
        includeLogcat: Boolean = true,
    ): ExportResult {
        val ctx = context.applicationContext
        flushWriter()
        val content = buildExportText(ctx, extraState = extraState, includeLogcat = includeLogcat)
        val bytes = content.toByteArray(Charsets.UTF_8)
        val fileName = "${LOG_FILE_PREFIX}${formatFileStamp()}$LOG_FILE_SUFFIX"

        // 1) Try removable USB flash drive roots first so testers can pull the key and send the file.
        // Never pre-filter with canWrite(): Android 9 /mnt/media_rw and FUSE mounts can report false
        // negatives despite WRITE_MEDIA_STORAGE. Try writing directly and log any refusal cleanly.
        val usbRoots = usbRootsOverride ?: findUsbCandidateDirs(ctx)
        for (root in usbRoots) {
            val target = File(root, fileName)
            val err = writeSafelyWithError(target, bytes)
            if (err == null) {
                i("MG4PlayLog", "Exported log to USB: ${target.absolutePath} (${bytes.size} B)")
                return ExportResult(
                    ok = true,
                    destination = Destination.USB,
                    path = target.absolutePath,
                    bytesWritten = bytes.size.toLong(),
                )
            }
            w("MG4PlayLog", "USB candidate ${root.absolutePath} refused log export: $err")
        }

        // 2) Fallback: public Downloads folder (or app-specific external Downloads if restricted).
        val downloadsCandidates = buildList {
            if (downloadsDirOverride != null) {
                add(downloadsDirOverride)
            } else {
                @Suppress("DEPRECATION")
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let(::add)
                ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let(::add)
            }
        }
        var lastError: String? = null
        for (dir in downloadsCandidates) {
            val target = File(dir, fileName)
            val err = writeSafelyWithError(target, bytes)
            if (err == null) {
                i("MG4PlayLog", "Exported log to Downloads: ${target.absolutePath} (${bytes.size} B)")
                return ExportResult(
                    ok = true,
                    destination = Destination.DOWNLOADS,
                    path = target.absolutePath,
                    bytesWritten = bytes.size.toLong(),
                )
            }
            lastError = err
        }

        // 3) Last resort: app-private files directory.
        val internalTarget = File(File(ctx.filesDir, LOG_DIR_NAME), fileName)
        val internalErr = writeSafelyWithError(internalTarget, bytes)
        if (internalErr == null) {
            i("MG4PlayLog", "Exported log to internal storage: ${internalTarget.absolutePath} (${bytes.size} B)")
            return ExportResult(
                ok = true,
                destination = Destination.INTERNAL,
                path = internalTarget.absolutePath,
                bytesWritten = bytes.size.toLong(),
            )
        }

        return ExportResult(ok = false, error = internalErr ?: lastError ?: "No writable destination found")
    }

    internal fun buildExportText(
        context: Context,
        extraState: String = "",
        includeLogcat: Boolean = true,
    ): String {
        val sb = StringBuilder(64 * 1024)
        sb.append(buildHeader(context, extraState = extraState, includeSettings = isUserUnlocked(context)))
        sb.append("\n=== MG4Play Persistent Log ===\n")

        val persistentText = readRecentPersistentLogs()
        if (persistentText.isNotEmpty()) {
            sb.append(persistentText)
            if (!persistentText.endsWith('\n')) sb.append('\n')
        } else {
            val mem = snapshotMemoryLines()
            if (mem.isEmpty()) {
                sb.append("(no persistent lines captured yet)\n")
            } else {
                mem.forEach { sb.append(it).append('\n') }
            }
        }

        if (includeLogcat) {
            sb.append("\n=== Recent Logcat (filtered & redacted) ===\n")
            sb.append(captureFilteredLogcat())
        }
        return sb.toString()
    }

    internal fun buildHeader(
        context: Context,
        extraState: String = "",
        includeSettings: Boolean = true,
    ): String {
        val firmware = runCatching { FirmwareInfo.getGeneration().name }.getOrDefault("UNKNOWN")
        val sb = StringBuilder(1024)
        sb.append("=== MG4Play Diagnostic Log ===\n")
        sb.append("exportedAt=").append(formatTimestamp()).append('\n')
        sb.append("version=").append(BuildConfig.VERSION_NAME)
            .append(" (code=").append(BuildConfig.VERSION_CODE).append(")\n")
        sb.append("firmware=").append(firmware).append('\n')
        sb.append("android=").append(Build.VERSION.RELEASE)
            .append(" (sdk=").append(Build.VERSION.SDK_INT).append(") ")
            .append("model=").append(Build.MODEL).append(' ')
            .append("build=").append(Build.DISPLAY).append('\n')
        if (includeSettings) {
            val settings = runCatching { Mg4PlaySettings(context) }.getOrNull()
            if (settings != null) {
                sb.append("settings: wireless=").append(settings.wirelessEnabled)
                    .append(" autoBt=").append(settings.autoConnectOnBluetooth)
                    .append(" wifiCh=").append(settings.wifiChannel)
                    .append(" uiSizeMm=").append(settings.uiSize.widthMillimeters)
                    .append(" night=").append(settings.nightMode.key)
                    .append(" fullscreen=").append(settings.fullscreenMode.key)
                    .append(" rhd=").append(settings.rightHandDrive)
                    .append(" mapOn=").append(settings.clusterMapEnabled)
                    .append(" mapTarget=").append(settings.mapTarget.key)
                    .append(" mapContent=").append(settings.clusterMapContent.name)
                    .append(" clusterMedia=").append(settings.clusterMediaEnabled)
                    .append(" evTelemetry=").append(settings.evTelemetryEnabled)
                    .append('\n')
            }
        }
        if (extraState.isNotBlank()) {
            sb.append("state: ").append(redact(extraState)).append('\n')
        }
        return sb.toString()
    }

    private fun readRecentPersistentLogs(): String = synchronized(fileLock) {
        val dir = activeLogDir ?: appContext?.let { resolvePersistentDir(it) } ?: return@synchronized ""
        val files = dir.listFiles { _, name ->
            name.startsWith(LOG_FILE_PREFIX) && name.endsWith(LOG_FILE_SUFFIX)
        }?.sortedBy { it.lastModified() } ?: return@synchronized ""
        if (files.isEmpty()) return@synchronized ""

        val selected = ArrayList<File>()
        var remaining = MAX_EXPORT_PERSISTENT_BYTES.toLong()
        for (file in files.asReversed()) {
            if (remaining <= 0L) break
            selected.add(file)
            remaining -= file.length().coerceAtLeast(0L)
        }
        selected.reverse()

        val sb = StringBuilder()
        var budget = MAX_EXPORT_PERSISTENT_BYTES
        for (file in selected) {
            if (budget <= 0) break
            runCatching {
                val tail = readTailBytes(file, budget)
                val text = tail.toString(Charsets.UTF_8)
                sb.append("--- ").append(file.name).append(" ---\n")
                if (file.length() > budget) {
                    sb.append("...(truncated)...\n")
                }
                sb.append(text)
                if (!sb.endsWith('\n')) sb.append('\n')
                budget -= tail.size
            }
        }
        sb.toString()
    }

    private fun readTailBytes(file: File, maxBytes: Int): ByteArray {
        val length = file.length()
        if (length <= 0L || maxBytes <= 0) return ByteArray(0)
        val toRead = minOf(length, maxBytes.toLong()).toInt()
        val start = length - toRead
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            return buf
        }
    }

    internal fun filterLogcatLines(
        lines: Sequence<String>,
        maxLines: Int = MAX_EXPORT_LOGCAT_LINES,
    ): List<String> {
        if (maxLines <= 0) return emptyList()
        val ring = ArrayDeque<String>(minOf(maxLines, 256))
        for (line in lines) {
            if (LOGCAT_TAG_FILTER.containsMatchIn(line)) {
                if (ring.size >= maxLines) {
                    ring.removeFirst()
                }
                ring.addLast(redact(line))
            }
        }
        return ring.toList()
    }

    private fun captureFilteredLogcat(): String {
        val lines = ArrayDeque<String>(minOf(MAX_EXPORT_LOGCAT_LINES, 256))
        val linesLock = Any()
        var process: Process? = null
        return try {
            process = ProcessBuilder("logcat", "-d", "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            val proc = process
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            if (LOGCAT_TAG_FILTER.containsMatchIn(line)) {
                                val clean = redact(line)
                                synchronized(linesLock) {
                                    if (lines.size >= MAX_EXPORT_LOGCAT_LINES) {
                                        lines.removeFirst()
                                    }
                                    lines.addLast(clean)
                                }
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            readerThread.join(DEFAULT_LOGCAT_TIMEOUT_MS)
            runCatching { proc.inputStream.close() }
            runCatching { proc.destroy() }
            if (proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
            synchronized(linesLock) {
                if (lines.isEmpty()) {
                    "(no matching logcat lines)\n"
                } else {
                    lines.joinToString("\n", postfix = "\n")
                }
            }
        } catch (err: Exception) {
            runCatching { process?.destroyForcibly() }
            "(logcat unavailable: ${err.javaClass.simpleName}: ${err.message})\n"
        }
    }

    internal fun findUsbCandidateDirs(context: Context): List<File> {
        val candidates = LinkedHashSet<File>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val sm = context.getSystemService(StorageManager::class.java)
            if (sm != null) {
                runCatching {
                    sm.storageVolumes
                        .filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
                        .flatMap { v ->
                            val path = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                v.directory
                            } else {
                                runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as? File }.getOrNull()
                                    ?: runCatching { (v.javaClass.getMethod("getPath").invoke(v) as? String)?.let(::File) }.getOrNull()
                            }
                            listOfNotNull(
                                path,
                                v.uuid?.takeIf { it.isNotBlank() }?.let { File("/mnt/media_rw/$it") },
                            )
                        }
                }.getOrDefault(emptyList()).forEach { candidates.add(it) }
            }
        }

        // App-specific folders on removable volumes (writable without storage permissions).
        runCatching {
            context.getExternalFilesDirs(null)
                ?.filterNotNull()
                ?.filter { dir -> runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false) }
                .orEmpty()
        }.getOrDefault(emptyList()).forEach { candidates.add(it) }

        // Legacy /storage/* fallback only when StorageManager / getExternalFilesDirs found nothing.
        if (candidates.isEmpty()) {
            val children = runCatching { File("/storage").listFiles() }.getOrNull().orEmpty()
            for (child in children) {
                val name = child.name.lowercase(Locale.ROOT)
                if (name == "emulated" || name == "enc_emulated" || name == "self" || name == "sdcard0") continue
                if (runCatching { child.isDirectory }.getOrDefault(false)) {
                    candidates.add(child)
                }
            }
        }
        return candidates.toList()
    }

    private fun isUserUnlocked(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        } else {
            true
        }
    }.getOrDefault(true)

    private fun ensureFileOpenLocked(context: Context): File? = synchronized(fileLock) {
        currentLogFile?.let { return@synchronized it }
        val dir = resolvePersistentDir(context) ?: return@synchronized null
        rotateLogs(dir)
        val file = createTimestampedFile(dir)
        activeLogDir = dir
        currentLogFile = file
        appendRawLocked(file, buildHeader(context, extraState = "event=app_start", includeSettings = isUserUnlocked(context)))
        appendRawLocked(file, "${formatTimestamp()} I/MG4Play: Persistent log started: ${file.name}\n")
        file
    }

    private fun resolvePersistentDir(context: Context): File? {
        val candidates = listOfNotNull(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, LOG_DIR_NAME) },
            File(context.filesDir, LOG_DIR_NAME),
        )
        for (dir in candidates) {
            if (runCatching { dir.exists() || dir.mkdirs() }.getOrDefault(false) && dir.canWrite()) {
                return dir
            }
        }
        return null
    }

    private fun createTimestampedFile(dir: File): File {
        val base = "$LOG_FILE_PREFIX${formatFileStamp()}"
        var candidate = File(dir, "$base$LOG_FILE_SUFFIX")
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$idx$LOG_FILE_SUFFIX")
            idx++
        }
        return candidate
    }

    private fun appendLineToFileLocked(file: File, line: String) {
        var target = file
        if (target.length() >= MAX_SINGLE_FILE_BYTES) {
            val dir = target.parentFile ?: return
            rotateLogs(dir)
            val next = createTimestampedFile(dir)
            currentLogFile = next
            target = next
            appendRawLocked(target, "--- log rotated ---\n")
        }
        appendRawLocked(target, "$line\n")
    }

    private fun appendRawLocked(file: File, text: String) {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        FileOutputStream(file, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    internal fun writeSafelyWithError(target: File, bytes: ByteArray): String? {
        var opened = false
        return try {
            target.parentFile?.let { dir ->
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                    return "Cannot create directory ${dir.absolutePath}"
                }
            }
            FileOutputStream(target, false).use { out ->
                opened = true
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val written = target.length()
            if (written < bytes.size) {
                runCatching { target.delete() }
                return "Short write ($written of ${bytes.size} bytes)"
            }
            null
        } catch (err: Exception) {
            if (opened) {
                runCatching { target.delete() }
            }
            "${err.javaClass.simpleName}: ${err.message}"
        }
    }

    private fun installCrashHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val ctx = appContext
                synchronized(fileLock) {
                    val file = currentLogFile ?: ctx?.let { ensureFileOpenLocked(it) }
                    if (file != null) {
                        val stack = redact(Log.getStackTraceString(throwable))
                        appendRawLocked(
                            file,
                            "${formatTimestamp()} E/CRASH: Uncaught exception on thread ${thread.name}\n$stack\n",
                        )
                    }
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun flushWriter() {
        runCatching { writer.submit {}.get(WRITER_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
    }

    private fun formatTimestamp(): String = lineDateFmt.get()!!.format(Date())

    private fun formatFileStamp(): String = fileDateFmt.get()!!.format(Date())

    internal fun resetForTests() {
        flushWriter()
        synchronized(memoryLock) {
            memoryLines.clear()
        }
        synchronized(fileLock) {
            currentLogFile = null
            activeLogDir = null
        }
        initialized.set(false)
    }
}
