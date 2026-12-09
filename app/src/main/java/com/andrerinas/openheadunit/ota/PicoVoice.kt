package com.andrerinas.openheadunit.ota

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Downloads the standalone engine only when the user asks for it. */
internal object PicoVoice {
    const val PACKAGE = "com.mg4link.picotts"
    const val INSTALL_RESULT = "com.andrerinas.openheadunit.PICO_INSTALL_RESULT"
    private const val APK_URL = "https://github.com/Skittle6938/MG4Link/releases/download/pico-tts-1.0/MG4Link-PicoTTS-1.0.apk"
    private const val APK_SHA256 = "df55eb4a90206a7260eceb5bec61be874bb27f036123385163d12a175a661a25"
    private const val MAX_BYTES = 8 * 1024 * 1024
    private val installing = AtomicBoolean()

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun install(context: Context) {
        val app = context.applicationContext
        if (isInstalled(app) || !installing.compareAndSet(false, true)) return
        Toast.makeText(app, R.string.dset_pico_voice_downloading, Toast.LENGTH_SHORT).show()
        Thread({
            try {
                val apk = File.createTempFile("pico-voice-", ".apk", app.cacheDir)
                try {
                    OtaNetwork.wifiFirst(app, "Pico TTS download") { network ->
                        val connection = OtaNetwork.get(network, URL(APK_URL), 8000, 30000, null)
                        val digest = MessageDigest.getInstance("SHA-256")
                        try {
                            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${connection.responseCode}" }
                            DigestInputStream(connection.inputStream, digest).use { input ->
                                apk.outputStream().use { output ->
                                    val copied = input.copyToLimited(output, MAX_BYTES)
                                    check(copied > 0) { "Empty APK" }
                                }
                            }
                        } finally {
                            connection.disconnect()
                        }
                        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                        check(sha256 == APK_SHA256) { "Pico APK checksum mismatch" }
                    }
                    check(app.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName == PACKAGE) {
                        "Unexpected Pico APK package"
                    }
                    OtaInstaller.installWithSession(app, apk, PACKAGE, INSTALL_RESULT)
                } finally {
                    apk.delete()
                }
            } catch (e: Exception) {
                AppLog.w("PicoVoice: ${e.message}")
                Handler(Looper.getMainLooper()).post { finish(app, R.string.dset_pico_voice_failed) }
            }
        }, "PicoVoiceInstall").start()
    }

    private fun DigestInputStream.copyToLimited(output: java.io.OutputStream, limit: Int): Int {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        var read = read(buffer)
        while (read != -1) {
            total += read
            check(total <= limit) { "Pico APK too large" }
            output.write(buffer, 0, read)
            read = read(buffer)
        }
        return total
    }

    fun finish(context: Context, message: Int) {
        installing.set(false)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
