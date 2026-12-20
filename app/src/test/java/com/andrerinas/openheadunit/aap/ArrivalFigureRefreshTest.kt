package com.andrerinas.openheadunit.aap

import android.app.Application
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
    private var figure: Int? = 42
    private val sent = mutableListOf<Int?>()
    private lateinit var refresh: ArrivalFigureRefresh

    private fun send() { sent += figure; refresh.onSent(figure) }

    private fun pass(seconds: Long) = ShadowLooper.idleMainLooper(seconds, TimeUnit.SECONDS)

    private fun start() {
        refresh = ArrivalFigureRefresh({ guiding }, { figure }, { send() })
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

    @Test fun `broadcasts close together keep a single watch`() {
        start()
        repeat(5) { send() }
        figure = 41
        pass(1)
        assertEquals(1, sent.count { it == 41 })
    }
}
