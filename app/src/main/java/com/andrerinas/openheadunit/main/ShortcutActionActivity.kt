package com.andrerinas.openheadunit.main

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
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
        val serviceAction = ShortcutActionPolicy.forwardServiceAction(rawAction)
        if (serviceAction != null) {
            AppLog.i("ShortcutActionActivity: forwarding $serviceAction")
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, AapService::class.java)
                        .setAction(serviceAction)
                        .putExtra(ShortcutActionPolicy.EXTRA_FROM_SHORTCUT, true),
                )
            }.onFailure {
                AppLog.w("ShortcutActionActivity: failed to start AapService for $serviceAction: ${it.message}")
            }
        } else if (rawAction != null) {
            AppLog.d("ShortcutActionActivity: ignoring unknown action $rawAction")
        }
        finish()
    }
}
