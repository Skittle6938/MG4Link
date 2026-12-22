package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Intent
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.MsgType
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.NavigationClusterStatus.NavigationStatusEnum
import com.andrerinas.openheadunit.contract.NavigationUpdateIntent
import com.andrerinas.openheadunit.hud.ArrivalBattery
import com.andrerinas.openheadunit.utils.Settings
import com.google.protobuf.MessageLite
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * What MG4Dash relies on: it ends the guidance after 8 s of silence, or at once on an empty message.
 * So the last guidance is repeated every 3 s while the route is followed, and an empty one never is.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = GuidanceRepeatTest.QuietApp::class, sdk = [28])
class GuidanceRepeatTest {
    /** The app without what it starts in the car: only its settings are read here. */
    @android.annotation.SuppressLint("MissingSuperCall")
    class QuietApp : com.andrerinas.openheadunit.App() {
        override fun onCreate() = Unit
    }

    private val context: Application = RuntimeEnvironment.getApplication()
    private val received: List<Intent>
        get() = shadowOf(context).broadcastIntents.filter { it.action == NavigationUpdateIntent.action }
    private var alive = true
    private lateinit var navigation: AapNavigation

    @Before fun setUp() {
        ArrivalBattery.onRemaining(null, null)
        navigation = AapNavigation(context, Settings(context), alive = { alive })
    }

    @After fun tearDown() {
        alive = false
        pass(5)
        ArrivalBattery.onRemaining(null, null)
    }

    private fun pass(seconds: Long) = ShadowLooper.idleMainLooper(seconds, TimeUnit.SECONDS)

    private fun phone(type: Int, message: MessageLite) {
        assertTrue(navigation.process(AapNavigation.whole(type, message.toByteArray())))
    }

    private fun status(s: NavigationStatusEnum) = phone(MsgType.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE,
        NavigationStatus.NavigationClusterStatus.newBuilder().setStatus(s).build())

    private fun turnIn(meters: Int) = phone(MsgType.NEXTTURNDISTANCEANDTIME_VALUE,
        NavigationStatus.NextTurnDistanceEvent.newBuilder().setDistanceMeters(meters).setTimeToTurnSeconds(20).buildPartial())

    private fun guide() {
        status(NavigationStatusEnum.ACTIVE)
        turnIn(300)
        pass(1)
        assertEquals(1, received.size)
    }

    /** Broadcasts in the next [seconds]. */
    private fun during(seconds: Long): List<Intent> {
        val before = received.size
        pass(seconds)
        return received.drop(before)
    }

    @Test fun `the same guidance is repeated every 3 s while the car stands still`() {
        guide()
        val first = received.single()
        val repeats = during(60)
        assertEquals(20, repeats.size)
        repeats.forEach { intent ->
            assertEquals(first.action, intent.action)
            assertEquals(first.extras!!.keySet(), intent.extras!!.keySet())
            assertEquals(300, intent.getIntExtra("distance_meters", -1))
        }
    }

    @Test fun `the end of the guidance goes out once and is not repeated`() {
        guide()
        status(NavigationStatusEnum.INACTIVE)
        assertEquals(1, during(60).size)
    }

    @Test fun `a stop of the cluster ends it too`() {
        guide()
        phone(MsgType.INSTRUMENT_CLUSTER_STOP_VALUE, com.google.protobuf.Empty.getDefaultInstance())
        assertEquals(1, during(60).size)
    }

    @Test fun `a reroute waits for the new route, without the old one nor an empty message`() {
        guide()
        status(NavigationStatusEnum.REROUTING)
        assertEquals(1, during(20).size)
        status(NavigationStatusEnum.ACTIVE)
        turnIn(800)
        val after = during(10)
        assertEquals(4, after.size)
        after.forEach { assertEquals(800, it.getIntExtra("distance_meters", -1)) }
    }

    @Test fun `nothing more once the session ended`() {
        guide()
        alive = false
        assertEquals(0, during(60).size)
    }
}
