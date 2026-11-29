package com.andrerinas.openheadunit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.IntentFilter
import android.view.KeyEvent
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.protocol.messages.LocationUpdateEvent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.contract.KeyIntent
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.contract.MediaKeyIntent
import com.andrerinas.openheadunit.contract.ProjectionActivityRequest
import android.os.UserManager
import android.os.Build

class AapBroadcastReceiver : BroadcastReceiver() {

    companion object {
        val filter: IntentFilter by lazy {
            val filter = IntentFilter()
            filter.addAction(LocationUpdateIntent.action)
            filter.addAction(MediaKeyIntent.action)
            filter.addAction(ProjectionActivityRequest.action)
            filter
        }
    }

    private var fixes = 0

    /** One line every 5 fixes: what the phone gets, without the coordinates (#75). */
    private fun logSentFix(location: android.location.Location, carSensors: Boolean) {
        if (fixes++ % 5 != 0) return
        val age = System.currentTimeMillis() - location.time
        com.andrerinas.openheadunit.utils.AppLog.i(
            "[GPS] sent: provider=${location.provider} accuracy=${if (location.hasAccuracy()) "%.0f m".format(location.accuracy) else "none"} " +
                "age=${age} ms speed=${if (location.hasSpeed()) "%.1f m/s".format(location.speed) else "none"} " +
                "bearing=${if (location.hasBearing()) "%.0f".format(location.bearing) else "none"} " +
                (if (carSensors) com.andrerinas.openheadunit.aap.VehicleSensors.lastSent else "car data off"))
    }

    override fun onReceive(context: Context, intent: Intent) {
        val isLocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && 
                      !(context.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
        
        if (isLocked) return

        val component = App.provide(context)
        if (intent.action == LocationUpdateIntent.action) {
            val location = LocationUpdateIntent.extractLocation(intent)

            // Feed the single source of truth for geofence / night-by-area evaluation.
            com.andrerinas.openheadunit.location.LocationHolder.update(location)

            if (component.settings.useGpsForNavigation) {
                component.commManager.send(LocationUpdateEvent(location))
                logSentFix(location, component.settings.sendCarSensors)
            }

            if (location.latitude != 0.0 && location.longitude != 0.0) {
                // Only on change: a parked head unit delivers the same coordinates every few
                // seconds, and each write rewrites the whole preferences file. Same position in,
                // nothing to store.
                val stored = component.settings.lastKnownLocation
                if (stored.latitude != location.latitude || stored.longitude != location.longitude) {
                    component.settings.lastKnownLocation = location
                }
            }
        } else if (intent.action == MediaKeyIntent.action) {
            val event: KeyEvent? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(KeyIntent.extraEvent, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(KeyIntent.extraEvent)
            }
            event?.let {
                component.commManager.sendKey(
                    it.keyCode, it.action == KeyEvent.ACTION_DOWN, it.downTime, "media-key-intent"
                )
            }
        } else if (intent.action == ProjectionActivityRequest.action){
            if (component.commManager.connectionState.value is CommManager.ConnectionState.TransportStarted) {
                val aapIntent = AapProjectionActivity.intent(context)
                aapIntent.putExtra(AapProjectionActivity.EXTRA_FOCUS, true)
                context.startActivity(aapIntent)
            }
        }
    }
}

