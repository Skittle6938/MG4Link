package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.NavigationManeuver.NavigationType
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.NextTurnDetail.NextEvent
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.NextTurnDetail.Side
import com.andrerinas.openheadunit.contract.NavigationUpdateIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #74 for every input there is: the exit angle and number count in the direction of traffic, so a
 * clockwise (UK) roundabout drawn the other way puts the exit on the wrong side. Every maneuver
 * type, older turn event, side and steering side: all 6,688 combinations.
 */
class RoundaboutDirectionPropertyTest {

    private val types: List<NavigationType?> = NavigationType.values().toList() + null
    private val events: List<NextEvent?> = NextEvent.values().toList() + null
    private val sides: List<Side?> = Side.values().toList() + null

    private val clockwiseTypes = setOf(NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW, NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE)
    private val counterClockwiseTypes = setOf(NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW, NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE)
    private val roundaboutTypes = clockwiseTypes + counterClockwiseTypes + setOf(NavigationType.ROUNDABOUT_ENTER, NavigationType.ROUNDABOUT_EXIT)
    private val roundaboutEvents = setOf(NextEvent.ROUNDABOUT_ENTER, NextEvent.ROUNDABOUT_EXIT, NextEvent.ROUNDABOUT_ENTER_AND_EXIT)

    private fun forEvery(check: (NavigationType?, NextEvent?, Side?, Boolean, Int) -> Unit) {
        for (type in types) for (event in events) for (side in sides) for (rhd in listOf(false, true)) {
            val direction = AapNavigationHelper.roundaboutDirection(type, event, side, rhd)
            try {
                check(type, event, side, rhd, direction)
            } catch (e: AssertionError) {
                throw AssertionError("Counterexample: type $type, event $event, side $side, right-hand drive $rhd gave $direction", e)
            }
        }
    }

    @Test fun `a type that says which way decides alone`() = forEvery { type, _, _, _, direction ->
        if (type in clockwiseTypes) assertEquals(NavigationUpdateIntent.ROUNDABOUT_CLOCKWISE, direction)
        if (type in counterClockwiseTypes) assertEquals(NavigationUpdateIntent.ROUNDABOUT_COUNTER_CLOCKWISE, direction)
    }

    @Test fun `not a roundabout is unknown, and a newer type that is not one wins over an older event`() = forEvery { type, event, _, _, direction ->
        val roundabout = if (type != null) type in roundaboutTypes else event in roundaboutEvents
        if (!roundabout) assertEquals(NavigationUpdateIntent.ROUNDABOUT_UNKNOWN, direction)
    }

    @Test fun `a roundabout always gets a direction`() = forEvery { type, event, _, _, direction ->
        val roundabout = if (type != null) type in roundaboutTypes else event in roundaboutEvents
        if (roundabout) assertNotEquals(NavigationUpdateIntent.ROUNDABOUT_UNKNOWN, direction)
        assertTrue(direction in 0..2)
    }

    @Test fun `traffic on the other side turns the other way`() = forEvery { type, event, side, rhd, direction ->
        if (type in clockwiseTypes || type in counterClockwiseTypes || direction == NavigationUpdateIntent.ROUNDABOUT_UNKNOWN) return@forEvery
        val mirrored = when (side) { Side.LEFT -> Side.RIGHT; Side.RIGHT -> Side.LEFT; else -> side }
        assertEquals(3 - direction, AapNavigationHelper.roundaboutDirection(type, event, mirrored, !rhd))
    }
}
