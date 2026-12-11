package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.contract.NavigationUpdateIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #104: the guidance broadcast is sent with a permission its receivers must hold. Nobody can hold
 * a permission no app declares, so the manifest has to declare the very name it is sent with.
 */
class NavigationUpdateManifestTest {
    private fun permissions(path: String): List<Element> {
        // Unit tests run from the module's folder.
        val file = listOf(path, "app/$path").map(::File).first { it.exists() }
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val nodes = root.getElementsByTagName("permission")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test fun `the permission the broadcast is sent with is declared, open to any app that asks for it`() {
        val permission = permissions("src/main/AndroidManifest.xml")
            .firstOrNull { it.getAttribute("android:name") == NavigationUpdateIntent.BROADCAST_PERMISSION }
        assertNotNull("${NavigationUpdateIntent.BROADCAST_PERMISSION} is declared by no app", permission)
        assertEquals("normal", permission!!.getAttribute("android:protectionLevel"))
    }

    @Test fun `the debug build takes that same declaration away for its own`() {
        val removed = permissions("src/debug/AndroidManifest.xml")
            .filter { it.getAttribute("tools:node") == "remove" }.map { it.getAttribute("android:name") }
        assertEquals(listOf(NavigationUpdateIntent.BROADCAST_PERMISSION), removed)
    }
}
