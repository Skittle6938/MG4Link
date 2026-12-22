package com.andrerinas.openheadunit.aap

import android.app.Application
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus.NavigationClusterStatus.NavigationStatusEnum
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** The battery at arrival other apps get follows the one the extra map's drop shows. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArrivalFigureRefreshTest {
    private var guiding = true
    private var following = false
    private var figure: Int? = 42
    private val sent = mutableListOf<Int?>()
    private lateinit var refresh: ArrivalFigureRefresh

    private fun send() { sent += figure; refresh.onSent(figure) }

    private fun pass(seconds: Long) = ShadowLooper.idleMainLooper(seconds, TimeUnit.SECONDS)

    private fun start() {
        refresh = ArrivalFigureRefresh({ guiding }, { figure }, { send() }, { following })
        send()
    }

    @Test fun `a new figure is sent within a second, the same one is not repeated`() {
        start()
        pass(10)
        assertEquals(listOf<Int?>(42), sent)
        figure = 41
        pass(1)
        assertEquals(listOf<Int?>(42, 41), sent)
        pass(10)
        assertEquals(listOf<Int?>(42, 41), sent)
        figure = 40
        pass(1)
        assertEquals(listOf<Int?>(42, 41, 40), sent)
    }

    @Test fun `a figure that goes away is sent too`() {
        start()
        figure = null
        pass(1)
        assertEquals(listOf(42, null), sent)
    }

    @Test fun `nothing more once the guidance or the session ended`() {
        start()
        guiding = false
        figure = 41
        pass(60)
        assertEquals(listOf<Int?>(42), sent)
        // The next navigation message starts it again.
        guiding = true
        send()
        figure = 39
        pass(1)
        assertEquals(listOf<Int?>(42, 41, 39), sent)
    }

    @Test fun `a followed route the phone is silent about is repeated until it ends`() {
        following = true
        guiding = false // Its last distance is old: the car has stood still for a while.
        start()
        pass(60)
        assertEquals(21, sent.size) // Every 3 s, MG4Dash waits 8 s.
        following = false
        pass(60)
        assertEquals(21, sent.size)
    }

    @Test fun `messages of the phone put the repeat off`() {
        following = true
        start()
        repeat(10) { pass(2); send() }
        assertEquals(11, sent.size)
    }

    @Test fun `a route is followed until the phone says otherwise`() {
        val snapshot = AapNavigationHelper.NavigationSnapshot()
        fun status(s: NavigationStatusEnum) {
            snapshot.clusterStatus = AapNavigationHelper.TimedMessage(
                NavigationStatus.NavigationClusterStatus.newBuilder().setStatus(s).build(), 0)
        }
        assertEquals(false, AapNavigation.followsRoute(snapshot))
        snapshot.navigationState = AapNavigationHelper.TimedMessage(NavigationStatus.NavigationState.newBuilder()
            .addDestinations(NavigationStatus.NavigationDestination.getDefaultInstance()).build(), 0)
        assertEquals(true, AapNavigation.followsRoute(snapshot))
        status(NavigationStatusEnum.INACTIVE)
        assertEquals(false, AapNavigation.followsRoute(snapshot))
        status(NavigationStatusEnum.UNAVAILABLE)
        assertEquals(false, AapNavigation.followsRoute(snapshot))
        snapshot.navigationState = null
        status(NavigationStatusEnum.REROUTING)
        assertEquals(true, AapNavigation.followsRoute(snapshot))
        status(NavigationStatusEnum.ACTIVE)
        assertEquals(true, AapNavigation.followsRoute(snapshot))
    }

    @Test fun `broadcasts close together keep a single watch`() {
        start()
        repeat(5) { send() }
        figure = 41
        pass(1)
        assertEquals(1, sent.count { it == 41 })
    }
}
