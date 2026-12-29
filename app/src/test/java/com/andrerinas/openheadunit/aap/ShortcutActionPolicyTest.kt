package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShortcutActionPolicyTest {

    @Test
    fun connectOnlyDispatchesWhenIdle() {
        assertEquals(
            ShortcutActionPolicy.ACTION_CONNECT,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_CONNECT, isBusy = false),
        )
        assertNull(
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_CONNECT, isBusy = true),
        )
    }

    @Test
    fun disconnectAndStopAlwaysDispatch() {
        assertEquals(
            ShortcutActionPolicy.ACTION_DISCONNECT,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_DISCONNECT, isBusy = true),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_DISCONNECT,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_DISCONNECT, isBusy = false),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_STOP_SERVICE,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_STOP_SERVICE, isBusy = true),
        )
    }

    @Test
    fun toggleFlipsBetweenConnectAndDisconnect() {
        assertEquals(
            ShortcutActionPolicy.ACTION_CONNECT,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION, isBusy = false),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_DISCONNECT,
            ShortcutActionPolicy.resolveServiceAction(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION, isBusy = true),
        )
    }

    @Test
    fun unknownOrNullActionIsIgnored() {
        assertNull(ShortcutActionPolicy.resolveServiceAction(null, isBusy = false))
        assertNull(ShortcutActionPolicy.resolveServiceAction("com.example.UNKNOWN", isBusy = false))
    }
}
