package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Control
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric because declare() writes to AppLog.
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class CarIntentProbeTest {
    @Test fun `the service is declared as Service field 18 with no settings, only when asked`() {
        val none = mutableListOf<Control.Service>()
        CarIntentProbe.declare(none, enabled = false)
        assertTrue(none.isEmpty())
        assertFalse(CarIntentProbe.declared)

        val services = mutableListOf<Control.Service>()
        CarIntentProbe.declare(services, enabled = true)
        assertTrue(CarIntentProbe.declared)
        val service = services.single()
        assertEquals(CarIntentProbe.CHANNEL, service.id)
        assertTrue(service.hasCarIntentService())
        // Field 18, length-delimited and empty: 92 01 00, what Android Auto 18.1 looks for.
        val bytes = service.toByteArray().map { it.toInt() and 0xff }
        assertEquals(listOf(0x08, CarIntentProbe.CHANNEL, 0x92, 0x01, 0x00), bytes)
    }

    @Test fun `the route from before the first test is kept and sent back as its final destination`() {
        CarIntentProbe.declare(mutableListOf(), enabled = true)
        assertEquals(null, CarIntentProbe.savedFinalDestination())
        CarIntentProbe.onNavigationState(listOf("A6", "Aire de l'Exemple, A6, km 100", "1 rue de l'Exemple", "75000 Ville"))
        CarIntentProbe.saveRouteOnce()
        CarIntentProbe.onNavigationState(listOf("Tour Eiffel", "Av. Gustave Eiffel, 75007 Paris"))
        CarIntentProbe.saveRouteOnce() // later tests keep the first route
        assertEquals("1 rue de l'Exemple, 75000 Ville", CarIntentProbe.savedFinalDestination())
        assertEquals("lines=2, same route=false, same final destination=false", CarIntentProbe.describe())
        // Back at the same place, with other charging stops: same final destination only.
        CarIntentProbe.onNavigationState(listOf("Aire B", "A7, km 20", "1 rue de l'Exemple", "75000 Ville"))
        assertEquals("lines=4, same route=false, same final destination=true", CarIntentProbe.describe())

        // A new connection forgets it, and nothing is kept while the service is not declared.
        CarIntentProbe.declare(mutableListOf(), enabled = false)
        CarIntentProbe.onNavigationState(listOf("1 rue de l'Exemple", "75000 Ville"))
        CarIntentProbe.saveRouteOnce()
        assertEquals(null, CarIntentProbe.savedFinalDestination())
    }

    @Test fun `the final destination is the last line when the count is odd, else the last two`() {
        assertEquals("1 rue de l'Exemple, 75000 Ville",
            CarIntentProbe.finalDestination(listOf("Aire de l'Exemple", "A6, km 100", "1 rue de l'Exemple, 75000 Ville")))
        assertEquals("Gare de Lyon, Place Louis-Armand, 75012 Paris",
            CarIntentProbe.finalDestination(listOf("Gare de Lyon", "Place Louis-Armand, 75012 Paris")))
        assertEquals("Lyon", CarIntentProbe.finalDestination(listOf("Lyon")))
        assertEquals(null, CarIntentProbe.finalDestination(emptyList()))
    }

    @Test fun `a navigate intent carries type 1 and the destination URI on the service's channel`() {
        val msg = CarIntentProbe.navigate("geo:48.8584,2.2945")
        assertEquals(CarIntentProbe.CHANNEL, msg.channel)
        assertEquals(0x8001, msg.type)
        val intent = msg.parse(Control.CarIntent.newBuilder()).build()
        assertEquals(CarIntentProbe.TYPE_NAVIGATE, intent.type)
        assertEquals("geo:48.8584,2.2945", intent.metadata)
    }
}
