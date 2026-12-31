/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) for MG4 steering-wheel and RUI media keys.
 */
package com.mg4play.carplay.protocol.airplay

import android.view.KeyEvent

/**
 * Maps Android / MG4 steering-wheel / `com.allgo.rui` key codes onto CarPlay HID media report
 * indices ([AirPlayHid.mediaReport]) and Siri / telephony actions.
 */
object CarPlayMediaButton {
    const val PLAY = 1
    const val PAUSE = 2
    const val PLAY_PAUSE = 3
    const val NEXT = 4
    const val PREVIOUS = 5

    /** Telephony HID indices ([AirPlayHid.telephonyReport]). */
    const val TELEPHONY_HOOK_SWITCH = 1
    const val TELEPHONY_DROP = 2

    fun opensSiri(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_ASSIST

    fun telephonyForKeyCode(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_CALL -> TELEPHONY_HOOK_SWITCH
        KeyEvent.KEYCODE_ENDCALL -> TELEPHONY_DROP
        else -> null
    }

    fun forKeyCode(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT -> NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PREVIOUS
        KeyEvent.KEYCODE_MEDIA_PLAY -> PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
        -> PLAY_PAUSE
        else -> null
    }
}
