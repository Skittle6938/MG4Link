package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** #78: the parts of the session state's contract that live in the manifest. */
class SessionStateManifestTest {
    private val manifest by lazy {
        // Unit tests run from the module's folder.
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    private fun elements(tag: String): List<Element> =
        (0 until manifest.getElementsByTagName(tag).length).map { manifest.getElementsByTagName(tag).item(it) as Element }

    @Test fun `the permission is declared with signature protection`() {
        val permission = elements("permission").firstOrNull { it.getAttribute("android:name") == SessionState.PERMISSION }
        assertNotNull("permission not declared", permission)
        assertEquals("signature", permission!!.getAttribute("android:protectionLevel"))
    }

    /**
     * A receiver registered with the permission as the one its sender must hold only gets the
     * broadcast if MG4Link holds it, and declaring a permission does not grant it: it has to be
     * requested too. An integrator fell into that on 2026-11-29.
     */
    @Test fun `MG4Link holds the permission it broadcasts the state with`() {
        val held = elements("uses-permission").map { it.getAttribute("android:name") }
        assertTrue("uses-permission missing for ${SessionState.PERMISSION}", SessionState.PERMISSION in held)
    }

    @Test fun `the query receiver demands the permission from the asking app`() {
        val receiver = elements("receiver").firstOrNull { it.getAttribute("android:name").endsWith("SessionStateReceiver") }
        assertNotNull("receiver missing", receiver)
        assertEquals(SessionState.PERMISSION, receiver!!.getAttribute("android:permission"))
    }
}
