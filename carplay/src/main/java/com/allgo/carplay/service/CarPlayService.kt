package com.allgo.carplay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.mg4play.carplay.Mg4PlaySessionState
import com.mg4play.carplay.R

/**
 * CarPlay background service keeping stock AllGo's exact component name
 * (`com.allgo.carplay.service/.CarPlayService`).
 *
 * Phase 1 provides the lifecycle skeleton, foreground notification channel, and clean
 * coexistence lease cleanup. Phase 2 implements the full 22-transaction `ICarPlayService`
 * Binder contract for `com.allgo.rui` and `MG4Dash` plus `/dev/socket/MFISocket`.
 */
class CarPlayService : Service() {

    private val stubBinder = Binder()

    override fun onBind(intent: Intent?): IBinder = stubBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Mg4PlaySessionState.publish(this, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_running))
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_FOREGROUND = "mg4play_foreground"
        private const val CHANNEL_ID = "mg4play_service"
        private const val NOTIFICATION_ID = 4101
    }
}
