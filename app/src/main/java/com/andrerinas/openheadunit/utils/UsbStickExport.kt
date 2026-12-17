package com.andrerinas.openheadunit.utils

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/**
 * Puts exported logs on a USB stick plugged into the car, when there is one. Exporting only to
 * Download/ left nothing on the stick, and the car has no file manager to move it there.
 *
 * Tried in order: the stick's root (the system user may write there with
 * WRITE_MEDIA_STORAGE), the same through /mnt/media_rw, then the app's own folder on the stick,
 * which any app may write to without a permission.
 */
object UsbStickExport {
    private const val TAG = "UsbStickExport"

    /** Tests and mockup renders: a stick at this folder in place of the car's volumes. */
    @Volatile internal var simulated: File? = null

    /** Mounted removable volumes, as directories. */
    fun stickRoots(context: Context): List<File> {
        simulated?.let { return listOf(it) }
        if (Build.VERSION.SDK_INT < 24) return emptyList()
        val sm = context.getSystemService(StorageManager::class.java) ?: return emptyList()
        return runCatching {
            sm.storageVolumes.filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }.flatMap { v ->
                val path = if (Build.VERSION.SDK_INT >= 30) v.directory
                else runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as? File }.getOrNull()
                    ?: runCatching { (v.javaClass.getMethod("getPath").invoke(v) as? String)?.let(::File) }.getOrNull()
                listOfNotNull(path, v.uuid?.let { File("/mnt/media_rw/$it") })
            }
        }.getOrElse { emptyList() }
    }

    /** The app's own folders on removable volumes (writable without any permission). */
    fun appFoldersOnSticks(context: Context): List<File> =
        if (simulated != null) emptyList()
        else context.getExternalFilesDirs(null).filterNotNull().filter { dir ->
            runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
        }

    /**
     * Copies [files] (name on the stick to source) into the first stick folder that takes them.
     * Returns that folder, or null when there is no stick or none could be written.
     */
    fun copyToStick(context: Context, files: List<Pair<String, File>>): File? {
        val roots = stickRoots(context)
        // The stick's root first, where the user looks for them; the app's folder only as a fallback.
        val candidates = roots + appFoldersOnSticks(context)
        if (candidates.isEmpty()) {
            AppLog.i("$TAG: no USB stick mounted")
            return null
        }
        for (dir in candidates) {
            val ok = runCatching {
                if (!dir.isDirectory && !dir.mkdirs()) error("cannot create the folder")
                for ((name, source) in files) syncedCopy(source, File(dir, name))
            }
            if (ok.isSuccess) {
                AppLog.i("$TAG: ${files.size} log(s) copied to ${dir.absolutePath}")
                return dir
            }
            AppLog.w("$TAG: ${dir.absolutePath} refused the logs (${ok.exceptionOrNull()?.message})")
        }
        return null
    }

    /**
     * Writes [text] as [name] in the first stick folder that takes it: the stick's root, else the
     * app's folder on it. Returns the file, or null when there is no stick or none could be written.
     */
    fun writeToStick(context: Context, name: String, text: String): File? {
        val candidates = stickRoots(context) + appFoldersOnSticks(context)
        if (candidates.isEmpty()) {
            AppLog.i("$TAG: no USB stick mounted")
            return null
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        for (dir in candidates) {
            val target = File(dir, name)
            val ok = runCatching {
                if (!dir.isDirectory && !dir.mkdirs()) error("cannot create the folder")
                syncedWrite(bytes, target)
            }
            if (ok.isSuccess) {
                AppLog.i("$TAG: ${target.absolutePath} written (${bytes.size} bytes)")
                return target
            }
            target.delete()
            AppLog.w("$TAG: ${dir.absolutePath} refused $name (${ok.exceptionOrNull()?.message})")
        }
        return null
    }

    /**
     * The files of every stick folder (its root and the app's folder on it) that [accept] takes. A
     * stick seen at two places (its volume and /mnt/media_rw) gives each file once.
     */
    fun filesOnSticks(context: Context, accept: (File) -> Boolean): List<File> =
        (stickRoots(context) + appFoldersOnSticks(context)).distinct()
            .flatMap { dir -> runCatching { dir.listFiles()?.toList() }.getOrNull().orEmpty() }
            .filter { it.isFile && accept(it) }
            .distinctBy { it.name to it.length() }

    /** [bytes] written to [target] and forced onto the stick, as [syncedCopy]. */
    private fun syncedWrite(bytes: ByteArray, target: File) {
        java.io.FileOutputStream(target, false).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        val written = target.length()
        if (written < bytes.size) error("${target.name}: $written of ${bytes.size} bytes written")
    }

    /**
     * Copies [source] to [target] and forces it onto the stick before returning. Without the sync
     * the data can sit in the car's memory, and a stick pulled out right after the export ended
     * up with empty files (#30).
     */
    private fun syncedCopy(source: File, target: File) {
        val expected = source.length()
        source.inputStream().use { input ->
            java.io.FileOutputStream(target, false).use { output ->
                input.copyTo(output)
                output.flush()
                output.fd.sync()
            }
        }
        val written = target.length()
        if (written < expected) error("${target.name}: $written of $expected bytes written")
    }
}
