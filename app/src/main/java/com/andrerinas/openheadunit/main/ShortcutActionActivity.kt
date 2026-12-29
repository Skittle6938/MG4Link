package com.andrerinas.openheadunit.main

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Invisible trampoline activity for Android app shortcuts (used by launchers and MG4Control
 * steering-wheel bindings). Forwards the requested action straight to [AapService] and finishes
 * immediately without showing a screen or asking for confirmation.
 */
class ShortcutActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rawAction = intent?.action
        val isBusy = runCatching { App.provide(this).commManager.isBusy }.getOrDefault(false)
        val serviceAction = ShortcutActionPolicy.resolveServiceAction(rawAction, isBusy)
        if (serviceAction != null) {
            AppLog.i("ShortcutActionActivity: $rawAction (isBusy=$isBusy) -> $serviceAction")
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, AapService::class.java).setAction(serviceAction),
                )
            }.onFailure {
                AppLog.w("ShortcutActionActivity: failed to start AapService for $serviceAction: ${it.message}")
            }
        } else if (rawAction != null) {
            AppLog.d("ShortcutActionActivity: ignoring $rawAction (isBusy=$isBusy)")
        }
        finish()
    }
}
