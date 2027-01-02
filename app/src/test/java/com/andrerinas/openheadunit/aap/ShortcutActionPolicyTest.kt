package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.BluetoothCandidate
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.Decision
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.NO_TIMESTAMP
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.SHORTCUT_CONNECT_CORRELATION_WINDOW_MS
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.TOGGLE_CONNECTING_DEBOUNCE_MS
import com.andrerinas.openheadunit.aap.ShortcutActionPolicy.TOGGLE_POST_CONNECT_GRACE_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutActionPolicyTest {

    @Test
    fun forwardServiceActionPassesSupportedActionsAndRejectsUnknown() {
        assertEquals(
            ShortcutActionPolicy.ACTION_CONNECT,
            ShortcutActionPolicy.forwardServiceAction(ShortcutActionPolicy.ACTION_CONNECT),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_DISCONNECT,
            ShortcutActionPolicy.forwardServiceAction(ShortcutActionPolicy.ACTION_DISCONNECT),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
            ShortcutActionPolicy.forwardServiceAction(ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION),
        )
        assertEquals(
            ShortcutActionPolicy.ACTION_STOP_SERVICE,
            ShortcutActionPolicy.forwardServiceAction(ShortcutActionPolicy.ACTION_STOP_SERVICE),
        )
        assertNull(ShortcutActionPolicy.forwardServiceAction(null))
        assertNull(ShortcutActionPolicy.forwardServiceAction("com.example.UNKNOWN"))
    }

    @Test
    fun connectOnlyStartsWhenIdleAndNotDebounced() {
        assertEquals(
            Decision.CONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_CONNECT,
                isConnected = false,
                isConnecting = false,
            ),
        )
        assertEquals(
            Decision.IGNORE_ALREADY_BUSY,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_CONNECT,
                isConnected = true,
                isConnecting = false,
            ),
        )
        assertEquals(
            Decision.IGNORE_ALREADY_BUSY,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_CONNECT,
                isConnected = false,
                isConnecting = true,
            ),
        )
        assertEquals(
            Decision.IGNORE_ALREADY_BUSY,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_CONNECT,
                isConnected = false,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 1_000L,
                nowMs = 1_000L + TOGGLE_CONNECTING_DEBOUNCE_MS - 1L,
            ),
        )
        assertEquals(
            Decision.CONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_CONNECT,
                isConnected = false,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 1_000L,
                nowMs = 1_000L + TOGGLE_CONNECTING_DEBOUNCE_MS,
            ),
        )
    }

    @Test
    fun dedicatedDisconnectAndStopAreAlwaysImmediateNeverBlockedByGrace() {
        assertEquals(
            Decision.DISCONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_DISCONNECT,
                isConnected = true,
                isConnecting = false,
                shortcutConnectedAtMs = 5_000L,
                nowMs = 5_200L,
            ),
        )
        assertEquals(
            Decision.CANCEL_CONNECTING,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_DISCONNECT,
                isConnected = false,
                isConnecting = true,
                shortcutConnectRequestedAtMs = 5_000L,
                nowMs = 5_100L,
            ),
        )
        assertEquals(
            Decision.DISCONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_DISCONNECT,
                isConnected = false,
                isConnecting = false,
            ),
        )
        assertEquals(
            Decision.STOP_SERVICE,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_STOP_SERVICE,
                isConnected = true,
                isConnecting = false,
                shortcutConnectedAtMs = 5_000L,
                nowMs = 5_100L,
            ),
        )
    }

    @Test
    fun toggleConnectsWhenIdleAndDebouncesRapidSecondPress() {
        assertEquals(
            Decision.CONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = false,
                nowMs = 10_000L,
            ),
        )
        // Within < 1.5 s debounce while connecting -> ignored.
        assertEquals(
            Decision.IGNORE_DEBOUNCE,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = true,
                shortcutConnectRequestedAtMs = 10_000L,
                nowMs = 10_000L + TOGGLE_CONNECTING_DEBOUNCE_MS - 1L,
            ),
        )
        // Within < 1.5 s even if probe has not yet flipped CommManager into Connecting -> ignored.
        assertEquals(
            Decision.IGNORE_DEBOUNCE,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 10_000L,
                nowMs = 10_500L,
            ),
        )
    }

    @Test
    fun toggleCancelsConnectingOnceDebounceWindowExpires() {
        assertEquals(
            Decision.CANCEL_CONNECTING,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = true,
                shortcutConnectRequestedAtMs = 10_000L,
                nowMs = 10_000L + TOGGLE_CONNECTING_DEBOUNCE_MS,
            ),
        )
        // Non-shortcut connecting attempt (e.g. auto-connect) cancels immediately without debounce.
        assertEquals(
            Decision.CANCEL_CONNECTING,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = true,
                shortcutConnectRequestedAtMs = NO_TIMESTAMP,
                nowMs = 10_100L,
            ),
        )
        // Once connecting attempt ended without connecting and >= 1.5 s elapsed -> retry connect.
        assertEquals(
            Decision.CONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 10_000L,
                nowMs = 10_000L + TOGGLE_CONNECTING_DEBOUNCE_MS,
            ),
        )
    }

    @Test
    fun toggleProtectsRecentlyConnectedShortcutSessionThenDisconnects() {
        // Session became Connected 2999 ms ago after shortcut connect -> ignored.
        assertEquals(
            Decision.IGNORE_POST_CONNECT_GRACE,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = true,
                isConnecting = false,
                shortcutConnectedAtMs = 20_000L,
                nowMs = 20_000L + TOGGLE_POST_CONNECT_GRACE_MS - 1L,
            ),
        )
        // Fast connect race: session already Connected < 1.5 s after shortcut request before
        // observer stamped shortcutConnectedAtMs -> still protected.
        assertEquals(
            Decision.IGNORE_POST_CONNECT_GRACE,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = true,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 20_000L,
                shortcutConnectedAtMs = NO_TIMESTAMP,
                nowMs = 20_400L,
            ),
        )
        // At exact 3000 ms boundary -> disconnects normally.
        assertEquals(
            Decision.DISCONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = true,
                isConnecting = false,
                shortcutConnectedAtMs = 20_000L,
                nowMs = 20_000L + TOGGLE_POST_CONNECT_GRACE_MS,
            ),
        )
        // Auto-connected session (not started via shortcut) disconnects immediately on toggle.
        assertEquals(
            Decision.DISCONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = true,
                isConnecting = false,
                shortcutConnectRequestedAtMs = NO_TIMESTAMP,
                shortcutConnectedAtMs = NO_TIMESTAMP,
                nowMs = 20_100L,
            ),
        )
    }

    @Test
    fun clockMovingBackwardsNeverLocksOutToggle() {
        assertEquals(
            Decision.DISCONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = true,
                isConnecting = false,
                shortcutConnectedAtMs = 50_000L,
                nowMs = 10_000L,
            ),
        )
        assertEquals(
            Decision.CONNECT,
            ShortcutActionPolicy.decide(
                shortcutAction = ShortcutActionPolicy.ACTION_TOGGLE_CONNECTION,
                isConnected = false,
                isConnecting = false,
                shortcutConnectRequestedAtMs = 50_000L,
                nowMs = 10_000L,
            ),
        )
    }

    @Test
    fun shouldRecordShortcutConnectedOnlyWithinCorrelationWindowOnce() {
        assertTrue(
            ShortcutActionPolicy.shouldRecordShortcutConnected(
                shortcutConnectRequestedAtMs = 1_000L,
                shortcutConnectedAtMs = NO_TIMESTAMP,
                nowMs = 1_000L + SHORTCUT_CONNECT_CORRELATION_WINDOW_MS - 1L,
            ),
        )
        assertFalse(
            ShortcutActionPolicy.shouldRecordShortcutConnected(
                shortcutConnectRequestedAtMs = 1_000L,
                shortcutConnectedAtMs = NO_TIMESTAMP,
                nowMs = 1_000L + SHORTCUT_CONNECT_CORRELATION_WINDOW_MS,
            ),
        )
        assertFalse(
            ShortcutActionPolicy.shouldRecordShortcutConnected(
                shortcutConnectRequestedAtMs = 1_000L,
                shortcutConnectedAtMs = 5_000L,
                nowMs = 6_000L,
            ),
        )
        assertFalse(
            ShortcutActionPolicy.shouldRecordShortcutConnected(
                shortcutConnectRequestedAtMs = NO_TIMESTAMP,
                shortcutConnectedAtMs = NO_TIMESTAMP,
                nowMs = 6_000L,
            ),
        )
    }

    @Test
    fun selectWirelessTargetPrefersRememberedThenFallsBackToConnectedNonApple() {
        // 1. Connected remembered phone wins in priority order.
        val linked = ShortcutActionPolicy.selectWirelessTarget(
            rememberedMacs = listOf("AA:AA:AA:AA:AA:01", "BB:BB:BB:BB:BB:02"),
            rememberedWirelessAllowed = { true },
            connectedBonded = listOf(
                BluetoothCandidate("bb:bb:bb:bb:bb:02", isApple = false, wirelessAllowed = true),
                BluetoothCandidate("CC:CC:CC:CC:CC:03", isApple = false, wirelessAllowed = true),
            ),
        )
        assertNotNull(linked)
        assertEquals("BB:BB:BB:BB:BB:02", linked!!.address)
        assertTrue(linked.isConnectedNow)
        assertFalse(linked.isFallback)

        // 2. Unconnected remembered phone is chosen before fallback.
        val remembered = ShortcutActionPolicy.selectWirelessTarget(
            rememberedMacs = listOf("AA:AA:AA:AA:AA:01"),
            rememberedWirelessAllowed = { true },
            connectedBonded = emptyList(),
        )
        assertNotNull(remembered)
        assertEquals("AA:AA:AA:AA:AA:01", remembered!!.address)
        assertFalse(remembered.isConnectedNow)
        assertFalse(remembered.isFallback)

        // 3. Fallback skips Apple devices and selects connected Android phone.
        val fallback = ShortcutActionPolicy.selectWirelessTarget(
            rememberedMacs = emptyList(),
            rememberedWirelessAllowed = { true },
            connectedBonded = listOf(
                BluetoothCandidate("11:11:11:11:11:11", isApple = true, wirelessAllowed = true),
                BluetoothCandidate("22:22:22:22:22:22", isApple = false, wirelessAllowed = true),
            ),
        )
        assertNotNull(fallback)
        assertEquals("22:22:22:22:22:22", fallback!!.address)
        assertTrue(fallback.isConnectedNow)
        assertTrue(fallback.isFallback)

        // 4. Only Apple device connected -> returns null (never pokes iPhone).
        assertNull(
            ShortcutActionPolicy.selectWirelessTarget(
                rememberedMacs = emptyList(),
                rememberedWirelessAllowed = { true },
                connectedBonded = listOf(
                    BluetoothCandidate("11:11:11:11:11:11", isApple = true, wirelessAllowed = true),
                ),
            ),
        )

        // 5. USB-only fallback device is excluded.
        assertNull(
            ShortcutActionPolicy.selectWirelessTarget(
                rememberedMacs = emptyList(),
                rememberedWirelessAllowed = { false },
                connectedBonded = listOf(
                    BluetoothCandidate("22:22:22:22:22:22", isApple = false, wirelessAllowed = false),
                ),
            ),
        )

        // 6. Legacy remembered iPhone (even when NOT connected over BT) is excluded via bondedDevices.
        assertNull(
            ShortcutActionPolicy.selectWirelessTarget(
                rememberedMacs = listOf("AA:11:22:33:44:55"),
                rememberedWirelessAllowed = { true },
                connectedBonded = emptyList(),
                bondedDevices = listOf(
                    BluetoothCandidate("AA:11:22:33:44:55", isApple = true, wirelessAllowed = true),
                ),
                bluetoothEnabled = true,
            ),
        )

        // 7. Unbonded stale remembered MAC does not shadow a live connected Android phone.
        val unbondedFallback = ShortcutActionPolicy.selectWirelessTarget(
            rememberedMacs = listOf("DE:AD:BE:EF:00:01"),
            rememberedWirelessAllowed = { true },
            connectedBonded = listOf(
                BluetoothCandidate("22:22:22:22:22:22", isApple = false, wirelessAllowed = true),
            ),
            bondedDevices = listOf(
                BluetoothCandidate("22:22:22:22:22:22", isApple = false, wirelessAllowed = true),
            ),
            bluetoothEnabled = true,
        )
        assertNotNull(unbondedFallback)
        assertEquals("22:22:22:22:22:22", unbondedFallback!!.address)
        assertTrue(unbondedFallback.isFallback)

        // 8. Bluetooth adapter disabled -> returns null even with remembered MACs.
        assertNull(
            ShortcutActionPolicy.selectWirelessTarget(
                rememberedMacs = listOf("AA:AA:AA:AA:AA:01"),
                rememberedWirelessAllowed = { true },
                connectedBonded = emptyList(),
                bondedDevices = emptyList(),
                bluetoothEnabled = false,
            ),
        )
    }

    @Test
    fun unknownOrNullActionIsIgnored() {
        assertEquals(
            Decision.IGNORE_UNKNOWN,
            ShortcutActionPolicy.decide(null, isConnected = false, isConnecting = false),
        )
        assertEquals(
            Decision.IGNORE_UNKNOWN,
            ShortcutActionPolicy.decide("com.example.UNKNOWN", isConnected = false, isConnecting = false),
        )
    }
}
