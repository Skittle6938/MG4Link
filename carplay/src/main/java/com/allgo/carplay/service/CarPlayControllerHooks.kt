package com.allgo.carplay.service

import android.view.MotionEvent
import android.view.Surface

/**
 * Runtime hooks connecting `ICarPlayService` Binder commands from `com.allgo.rui`, the stock MG4
 * launcher, steering-wheel controls, and `MG4Dash` to [com.mg4play.carplay.session.Mg4PlayController].
 */
interface CarPlayControllerHooks {
    fun onSurfaceChanged(surface: Surface?) {}
    fun onSurfaceSizeChanged(width: Int, height: Int) {}
    fun onTouchEvent(event: MotionEvent): Int = 0
    fun onKeyEvent(keyCode: Int, action: Int): Int = -1
    fun onPauseCarPlay(pause: Boolean) {}
    fun onResumeCarPlay() {}
    fun onStopSession() {}
    fun onStopSession(silentYield: Boolean) {
        onStopSession()
    }
    fun onScreenFocusChanged(focus: Int) {}
    fun onLaunchSiri(mode: Int): Int = -1
    fun onLaunchApp(appId: Int): Int = 0
    fun onDial(number: String): Int = -1
    fun onDisableTouchInput(disabled: Boolean) {}
    fun onNightModeChanged(nightMode: Boolean) {}
    fun requestConnect(forceYieldAndroidAuto: Boolean = true) {}
    fun siriStatus(): Int = 0
}
