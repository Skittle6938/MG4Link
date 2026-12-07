package com.andrerinas.openheadunit.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Google's speech engine, the voice MG4Link uses to say other apps' commands to the phone's
 * assistant (#71, #100). The car has no speech engine and the Google one may not be shipped with
 * MG4Link: the user installs it from Aptoide, the car's app store.
 */
object GoogleVoice {
    const val PACKAGE = "com.google.android.tts"
    const val APTOIDE = "cm.aptoide.pt"
    /** The app's Aptoide page name when it was checked (2026-12-07); asked again at every tap. */
    const val FALLBACK_UNAME = "teks-ke-pertuturan-google"
    private const val META_URL = "https://ws75.aptoide.com/api/7/app/getMeta/package_name=$PACKAGE"
    private const val TIMEOUT_MS = 5_000

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * The Aptoide page. Aptoide 10 on the car opens only https://<name>.<lang>.aptoide.com/app
     * links: a market:// link left it spinning.
     */
    fun aptoidePage(uname: String): String = "https://$uname.en.aptoide.com/app"

    /** The page name in Aptoide's answer about the app, or null. */
    fun unameFrom(json: String): String? = try {
        JSONObject(json).optJSONObject("data")?.optString("uname")?.takeIf { it.matches(Regex("[a-z0-9-]+")) }
    } catch (e: Exception) {
        null
    }

    /** Opens the voice's page in Aptoide, else in another store; [onFailed] when none can. */
    fun openStore(context: Context, onFailed: () -> Unit) {
        val app = context.applicationContext
        Thread({
            val uname = lookUpUname() ?: FALLBACK_UNAME
            Handler(Looper.getMainLooper()).post {
                val aptoide = Intent(Intent.ACTION_VIEW, Uri.parse(aptoidePage(uname))).setPackage(APTOIDE)
                val anyStore = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PACKAGE"))
                val opened = listOf(aptoide, anyStore).any { intent ->
                    try {
                        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (e: ActivityNotFoundException) {
                        false
                    }
                }
                if (!opened) {
                    AppLog.w("GoogleVoice: no app store can open $PACKAGE")
                    onFailed()
                }
            }
        }, "GoogleVoiceStore").start()
    }

    /** Pico TTS, which MG4Link installed up to 2.3.0: the phone's assistant often misheard it (#100). */
    const val OLD_PICO = "com.mg4link.picotts"
    private const val SETTING_DEFAULT_ENGINE = "tts_default_synth"

    /**
     * Removes the Pico TTS earlier versions installed, and makes Google's voice the default engine
     * when Pico was. Silent; does nothing without the permission (phone build).
     */
    fun removeOldPico(context: Context) {
        val app = context.applicationContext
        if (app.checkSelfPermission("android.permission.DELETE_PACKAGES") != PackageManager.PERMISSION_GRANTED) return
        Thread({
            try {
                val resolver = app.contentResolver
                if (android.provider.Settings.Secure.getString(resolver, SETTING_DEFAULT_ENGINE) == OLD_PICO) {
                    android.provider.Settings.Secure.putString(resolver, SETTING_DEFAULT_ENGINE,
                        if (isInstalled(app)) PACKAGE else "")
                }
                val installed = try {
                    app.packageManager.getPackageInfo(OLD_PICO, 0); true
                } catch (e: PackageManager.NameNotFoundException) {
                    false
                }
                if (!installed) return@Thread
                AppLog.i("GoogleVoice: removing Pico TTS installed by earlier versions")
                val done = android.app.PendingIntent.getBroadcast(app, 0,
                    Intent("com.allgo.app.androidauto.PICO_REMOVED").setPackage(app.packageName),
                    android.app.PendingIntent.FLAG_IMMUTABLE)
                app.packageManager.packageInstaller.uninstall(OLD_PICO, done.intentSender)
            } catch (e: Throwable) {
                AppLog.w("GoogleVoice: Pico removal failed: ${e.message}")
            }
        }, "PicoRemoval").start()
    }

    private fun lookUpUname(): String? = try {
        val connection = URL(META_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            unameFrom(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        AppLog.w("GoogleVoice: Aptoide lookup failed: ${e.message}")
        null
    }
}
