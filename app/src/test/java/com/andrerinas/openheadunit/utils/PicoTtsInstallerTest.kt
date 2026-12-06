package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.utils.PicoTtsInstaller.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PicoTtsInstallerTest {

    @Test fun `the engine is installed when the car does not have it`() {
        assertEquals(Action.INSTALL, PicoTtsInstaller.actionFor(2, null, sameSigner = false))
    }

    @Test fun `the same or a newer engine on the car is left alone`() {
        assertEquals(Action.NOTHING, PicoTtsInstaller.actionFor(2, 2, sameSigner = true))
        assertEquals(Action.NOTHING, PicoTtsInstaller.actionFor(2, 3, sameSigner = false))
    }

    @Test fun `an older engine is updated, or replaced when signed with another key`() {
        assertEquals(Action.INSTALL, PicoTtsInstaller.actionFor(3, 2, sameSigner = true))
        assertEquals(Action.REPLACE, PicoTtsInstaller.actionFor(3, 2, sameSigner = false))
    }

    /** The 5 MB engine was copied to the car's storage at every start just to be checked. */
    @Test fun `the engine checked for this MG4Link and installed as it was is not copied again`() {
        // Checked by MG4Link 2253, engine 2 installed: nothing to do.
        assertTrue(PicoTtsInstaller.alreadyChecked(2, 2253, ownVersion = 2253, installedVersion = 2))
        // Never checked, or checked by another MG4Link (which may bundle another engine).
        assertFalse(PicoTtsInstaller.alreadyChecked(-1, -2, ownVersion = 2253, installedVersion = 2))
        assertFalse(PicoTtsInstaller.alreadyChecked(2, 2252, ownVersion = 2253, installedVersion = 2))
        // Install failed or the engine was removed or replaced: checked again.
        assertFalse(PicoTtsInstaller.alreadyChecked(2, 2253, ownVersion = 2253, installedVersion = null))
        assertFalse(PicoTtsInstaller.alreadyChecked(2, 2253, ownVersion = 2253, installedVersion = 1))
    }

    @Test fun `the user's own default engine is kept`() {
        assertFalse(PicoTtsInstaller.shouldBecomeDefault("com.google.android.tts", currentInstalled = true))
        assertTrue(PicoTtsInstaller.shouldBecomeDefault(null, currentInstalled = false))
        assertTrue(PicoTtsInstaller.shouldBecomeDefault("", currentInstalled = false))
        assertTrue(PicoTtsInstaller.shouldBecomeDefault("com.removed.tts", currentInstalled = false))
    }
}
