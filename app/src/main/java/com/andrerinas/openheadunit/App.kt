package com.andrerinas.openheadunit

import androidx.appcompat.app.AppCompatDelegate
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.UserManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.main.BackgroundNotification

import com.andrerinas.openheadunit.launcher.LauncherAaClickHelper
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import android.os.SystemClock
import android.os.Process
import java.io.File

// Open for the direct-boot tests, which start it as the car does before the profile is unlocked.
open class App : Application() {

    private val component: AppComponent by lazy {
        AppComponent(this)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        com.andrerinas.openheadunit.ota.OtaPackageReplacedReceiver.rememberStartPath(this)
        runCatching { com.andrerinas.openheadunit.utils.Settings(this).retireVideoTestOptions() }

        com.evsuite.hardware.diag.CrashLogger.install(this, "MG4Link")



        // Enable vector drawable support on older Android versions
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)


        // Never touch AppComponent / credential-encrypted SharedPreferences while the user
        // profile is still locked. Boot receivers are directBootAware; constructing Settings
        // here used to crash the whole process with IllegalStateException before unlock.
        if (isUserUnlocked()) {
            // Before anything reads Settings: DiAuto used to be com.drivehub.diauto.mg4.
            com.andrerinas.openheadunit.utils.AllgoPackage.importOldSettings(this)

            val settings = Settings(this) // Create a Settings instance
            AppLog.init(settings, this) // Initialize AppLog with settings for conditional logging

            // Once per install: back to hardware video decoding, the FFmpeg decoder is gone.
            runCatching {
                val removed = com.andrerinas.openheadunit.utils.HardwareDecodingMigration.apply(
                    com.andrerinas.openheadunit.utils.SafePreferences.of(getSharedPreferences(Settings.PREFS_NAME, MODE_PRIVATE)))
                if (removed.isNotEmpty()) {
                    AppLog.i("Settings: software video decoding removed ($removed) - hardware decoding from now on")
                }
            }.onFailure { AppLog.w("Settings: hardware decoding migration failed: ${it.message}") }

            if (settings.batteryForGoogleMaps) {
                com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider.start(this)
            }

            // Sync auto-start settings to device-protected storage so that
            // BootCompleteReceiver, UsbAttachedActivity, and AutoStartReceiver
            // can read them during locked boot (before user unlock)
            Settings.syncAutoStartOnBootToDeviceStorage(this, Settings.startsWithCar(this))
            Settings.syncAutoStartOnUsbToDeviceStorage(this, settings.autoStartOnUsb)
            Settings.syncAutoStartBtMacsToDeviceStorage(this, settings.autoStartBluetoothDeviceMacs)

            // Enable OEM launcher Android Auto tile → DiAuto shortcut.
            LauncherAaClickHelper.enableService(this)

            // The app's own screens follow the car's day or night.
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        } else {
            AppLog.init(null, this) // Initialize with default logging if locked
            AppLog.w("App started in Direct Boot mode (locked). Settings access deferred.")
        }


        AppLog.d( "native library dir ${applicationInfo.nativeLibraryDir}")

        File(applicationInfo.nativeLibraryDir ?: "").listFiles()?.forEach { file ->
            AppLog.d( "   ${file.name}")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Use the system service directly so Direct Boot never forces AppComponent
            // (and therefore Settings) into existence before the user is unlocked.
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val serviceChannel = NotificationChannel(defaultChannel, "Headunit Service", NotificationManager.IMPORTANCE_LOW)
            serviceChannel.description = "Persistent service notification"
            serviceChannel.setShowBadge(false)
            notificationManager.createNotificationChannel(serviceChannel)

            val mediaChannel = NotificationChannel(BackgroundNotification.mediaChannel, "Media Playback", NotificationManager.IMPORTANCE_LOW)
            mediaChannel.setSound(null, null)
            mediaChannel.setShowBadge(false)
            notificationManager.createNotificationChannel(mediaChannel)

            val bootChannel = NotificationChannel(bootStartChannel, "Boot Auto-Start", NotificationManager.IMPORTANCE_HIGH)
            bootChannel.description = "Shown once after boot to open the app"
            bootChannel.setShowBadge(false)
            notificationManager.createNotificationChannel(bootChannel)
        }

        // Register the main broadcast receiver safely for Android 14+ using ContextCompat
        ContextCompat.registerReceiver(this, AapBroadcastReceiver(), AapBroadcastReceiver.filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun isUserUnlocked(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val userManager = getSystemService(Context.USER_SERVICE) as UserManager
            userManager.isUserUnlocked
        } else {
            true
        }
    }

    companion object {
        const val defaultChannel = "headunit_service_v2"
        const val bootStartChannel = "headunit_boot_start"
        val appStartTime = SystemClock.elapsedRealtime()
        var isPiPActive = false

        @Volatile
        var instance: App? = null
            private set


        fun get(context: Context): App {
            return context.applicationContext as App
        }
        fun provide(context: Context): AppComponent {
            return get(context).component
        }
    }
}
