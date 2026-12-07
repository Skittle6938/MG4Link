package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** #69 and #99: the strips' receiver, as other apps see it in the manifest. */
class SideMarginsManifestTest {
    private val manifest by lazy {
        // Unit tests run from the module's folder.
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    private fun receiver(): Element? {
        val list = manifest.getElementsByTagName("receiver")
        return (0 until list.length).map { list.item(it) as Element }
            .firstOrNull { it.getAttribute("android:name").endsWith("SideMarginReceiver") }
    }

    @Test fun `the full screen switch goes through the strips' receiver and its permission (#99)`() {
        val receiver = receiver()
        assertNotNull("receiver missing", receiver)
        assertEquals("com.allgo.app.androidauto.permission.RESERVE_MARGIN", receiver!!.getAttribute("android:permission"))
        val actions = receiver.getElementsByTagName("action").let { l -> (0 until l.length).map { (l.item(it) as Element).getAttribute("android:name") } }
        // The names are written out: apps outside this repository send them.
        assertEquals("com.allgo.app.androidauto.TOGGLE_FULLSCREEN", SideMargins.ACTION_TOGGLE_FULLSCREEN)
        assertTrue(SideMargins.ACTION_TOGGLE_FULLSCREEN in actions)
        assertTrue(SideMargins.ACTION_RESERVE_LEFT in actions)
        assertTrue(SideMargins.ACTION_RESERVE_RIGHT in actions)
    }
}
