package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.ChargeStopPreheatPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeStopPreheatPolicyTest {

    private fun decide(
        enabled: Boolean = true,
        navigating: Boolean = true,
        charger: Boolean = true,
        seconds: Int? = 20 * 60,
        heatingOn: Boolean? = false,
        owned: Boolean = false,
        last: Int? = null,
    ) = ChargeStopPreheatPolicy.decide(enabled, navigating, charger, seconds, 30 * 60, heatingOn, owned, last)

    @Test
    fun `chargers are told by name`() {
        assertTrue(ChargeStopPreheatPolicy.isCharger("IONITY Aire de Beaune"))
        assertTrue(ChargeStopPreheatPolicy.isCharger("Tesla Supercharger Mâcon"))
        assertTrue(ChargeStopPreheatPolicy.isCharger("Borne de recharge, Rue de la Gare"))
        assertFalse(ChargeStopPreheatPolicy.isCharger("12 Rue de la Paix, Paris"))
        assertFalse(ChargeStopPreheatPolicy.isCharger(null))
    }

    @Test
    fun `a service area is a charging stop when the battery reaches it low (#87)`() {
        assertTrue(ChargeStopPreheatPolicy.isChargingStop("Aire de Rosny Nord, 47", 35))
        assertFalse(ChargeStopPreheatPolicy.isChargingStop("Aire de Rosny Nord, 47", 60))
        assertFalse(ChargeStopPreheatPolicy.isChargingStop("Aire de Rosny Nord, 47", 40))
        // Without an estimate, a coffee stop cannot be told from a charge.
        assertFalse(ChargeStopPreheatPolicy.isChargingStop("Aire de Rosny Nord, 47", null))
        assertTrue(ChargeStopPreheatPolicy.isChargingStop("Aire d’Orgeval", 20))
        assertTrue(ChargeStopPreheatPolicy.isChargingStop("Cobham Services, M25", 20))
        assertTrue(ChargeStopPreheatPolicy.isChargingStop("Raststätte Lipperland", 20))
        // A network is a charger whatever the battery.
        assertTrue(ChargeStopPreheatPolicy.isChargingStop("IONITY Rosny", 90))
    }

    @Test
    fun `only whole words make a service area`() {
        assertFalse(ChargeStopPreheatPolicy.isServiceArea("Claire de Lune, 5 rue Haute"))
        assertFalse(ChargeStopPreheatPolicy.isServiceArea("12 Rue de la Paix, Paris"))
        assertTrue(ChargeStopPreheatPolicy.isServiceArea("AIRE DE BEAUNE TAILLY"))
        assertFalse(ChargeStopPreheatPolicy.isServiceArea(null))
    }

    @Test
    fun `heating comes on within the lead time before a charger`() {
        assertEquals(Action.TURN_ON, decide())
        assertEquals(Action.NONE, decide(seconds = 45 * 60))
        assertEquals(Action.NONE, decide(charger = false))
        assertEquals(Action.NONE, decide(enabled = false))
    }

    @Test
    fun `heating the driver switched on is never touched`() {
        assertEquals(Action.NONE, decide(heatingOn = true))
        assertEquals(Action.NONE, decide(heatingOn = true, charger = false))
        assertEquals(Action.NONE, decide(heatingOn = true, navigating = false))
    }

    @Test
    fun `heating DiAuto switched on goes off when the trip changes`() {
        assertEquals(Action.TURN_OFF, decide(heatingOn = true, owned = true, charger = false))
        assertEquals(Action.TURN_OFF, decide(heatingOn = true, owned = true, navigating = false, last = 15 * 60))
        assertEquals(Action.TURN_OFF, decide(heatingOn = true, owned = true, enabled = false))
    }

    @Test
    fun `heating stays on when the charger is reached`() {
        // Still ours at the charger: leaving it decides (#111).
        assertEquals(Action.NONE, decide(heatingOn = true, owned = true, navigating = false, last = 60))
        assertEquals(Action.NONE, decide(heatingOn = true, owned = true))
    }

    /** #111: leaving a charging stop for one beyond the lead time, the heating goes off until it is near. */
    @Test
    fun `heating DiAuto switched on goes off while the next charger is beyond the lead time`() {
        assertEquals(Action.TURN_OFF, decide(heatingOn = true, owned = true, seconds = 90 * 60))
        // Within the lead time plus a margin for new time estimates: kept.
        assertEquals(Action.NONE, decide(heatingOn = true, owned = true, seconds = 31 * 60))
        assertEquals(Action.NONE, decide(heatingOn = true, owned = true, seconds = null))
        // Then on again once the next charger is within the lead time.
        assertEquals(Action.NONE, decide(heatingOn = false, seconds = 90 * 60))
        assertEquals(Action.TURN_ON, decide(heatingOn = false, seconds = 25 * 60))
    }

    @Test
    fun `a driver switching it off takes over`() {
        assertEquals(Action.RELEASE, decide(heatingOn = false, owned = true))
    }

    private fun forecast(vararg charges: Boolean) = MapsEnergyForecast.Forecast(
        nextStop = MapsEnergyForecast.AtDistance(20_000, 9_000, 1_500), toEmpty = null, nextCharging = null,
        stops = charges.map { MapsEnergyForecast.Stop(null, if (it) MapsEnergyForecast.Charging(37_000, 350_000, 2_000) else null) },
        atMs = 0)

    @Test
    fun `with Maps' forecast, the charges it plans decide, no guessing from names`() {
        // A charge Maps plans at the next stop, whatever its name.
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(forecast(true, false), "Aire de Rosny Nord", 60, 2))
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(forecast(true, false), null, null, 2))
        // A stop before the destination with no charge planned: a coffee stop, even a service area at 20 %.
        assertFalse(ChargeStopPreheatPolicy.nextStopCharges(forecast(false, true, false), "Aire de Rosny Nord", 20, 3))
        // A charger the driver added by hand as a stop: Maps plans no charge there, its name counts.
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(forecast(false, true, false), "IONITY Rosny", 50, 3))
        // The destination: Maps plans no charge there, a charger picked as the destination still
        // counts, by its network's name or a service area reached low (#87).
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(forecast(false), "IONITY Rosny", 50, 1))
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(forecast(false), "Aire de Rosny Nord", 20, 1))
        assertFalse(ChargeStopPreheatPolicy.nextStopCharges(forecast(false), "Aire de Rosny Nord", 60, 1))
        assertFalse(ChargeStopPreheatPolicy.nextStopCharges(forecast(false), "Rue de la Paix", 5, 1))
        // Without a forecast, the old guess: names, and any stop before the destination.
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(null, "Aire de Rosny Nord", 20, 1))
        assertTrue(ChargeStopPreheatPolicy.nextStopCharges(null, "Rue de la Paix", 80, 2))
        assertFalse(ChargeStopPreheatPolicy.nextStopCharges(null, "Rue de la Paix", 80, 1))
    }
}
