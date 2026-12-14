package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** #107: any app that declares the tile's permission can lend a tile, whatever its signing key. */
class ProjectionTileManifestTest {
    private fun elements(tag: String): List<Element> {
        // Unit tests run from the module's folder.
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test fun `the tile's permission is open to any app that declares it`() {
        val permission = elements("permission").firstOrNull { it.getAttribute("android:name") == ProjectionTileService.PERMISSION }
        assertNotNull("${ProjectionTileService.PERMISSION} is not declared", permission)
        assertEquals("normal", permission!!.getAttribute("android:protectionLevel"))
    }

    @Test fun `the tile service demands that permission`() {
        val service = elements("service").firstOrNull { it.getAttribute("android:name") == ".aap.ProjectionTileService" }
        assertNotNull("the tile service is not declared", service)
        assertEquals(ProjectionTileService.PERMISSION, service!!.getAttribute("android:permission"))
        assertEquals("true", service.getAttribute("android:exported"))
    }
}
