package com.allgo.carplay.service

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CarPlayDashContractTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val connectCalls = mutableListOf<Boolean>()

    private val recordingHooks = object : CarPlayControllerHooks {
        override fun requestConnect(forceYieldAndroidAuto: Boolean) {
            connectCalls += forceYieldAndroidAuto
        }
    }

    @Before
    fun setUp() {
        connectCalls.clear()
        CarPlayService.autoStartController = false
        CarPlayService.controllerHooks = recordingHooks
    }

    @After
    fun tearDown() {
        CarPlayService.autoStartController = true
        CarPlayService.controllerHooks = null
        connectCalls.clear()
    }

    @Test
    fun `manifest declares mg4dash connect and shortcuts_pull meta-data`() {
        val pm = app.packageManager
        val appInfo = pm.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        assertTrue(
            "application meta-data mg4dash.connect must be true",
            appInfo.metaData?.getBoolean(CarPlayActivity.EXTRA_DASH_CONNECT, false) == true,
        )
        assertTrue(
            "application meta-data mg4dash.shortcuts_pull must be true",
            appInfo.metaData?.getBoolean("mg4dash.shortcuts_pull", false) == true,
        )

        val actInfo = pm.getActivityInfo(
            ComponentName(app.packageName, CarPlayActivity::class.java.name),
            PackageManager.GET_META_DATA,
        )
        assertTrue(
            "CarPlayActivity meta-data mg4dash.connect must be true",
            actInfo.metaData?.getBoolean(CarPlayActivity.EXTRA_DASH_CONNECT, false) == true,
        )
    }

    @Test
    fun `launch with mg4dash connect extra triggers connect once, removes extra, and keeps UI open`() {
        val intent = Intent(app, CarPlayActivity::class.java)
            .putExtra(CarPlayActivity.EXTRA_DASH_CONNECT, true)
        val controller = Robolectric.buildActivity(CarPlayActivity::class.java, intent)
            .create()
            .start()
            .resume()

        val activity = controller.get()
        assertEquals(listOf(true), connectCalls)
        assertFalse(activity.intent.hasExtra(CarPlayActivity.EXTRA_DASH_CONNECT))
        assertFalse("MG4Play UI must remain open for Settings / Export logs", activity.isFinishing)

        // Subsequent pause/resume must not re-trigger connect.
        controller.pause().resume()
        assertEquals(listOf(true), connectCalls)

        // A fresh onNewIntent with mg4dash.connect=true triggers connect again and consumes the extra.
        val newIntent = Intent(app, CarPlayActivity::class.java)
            .putExtra(CarPlayActivity.EXTRA_DASH_CONNECT, true)
        controller.newIntent(newIntent)
        assertEquals(listOf(true, true), connectCalls)
        assertFalse(activity.intent.hasExtra(CarPlayActivity.EXTRA_DASH_CONNECT))

        controller.pause().stop().destroy()
    }

    @Test
    fun `launch without mg4dash connect extra or restored from savedInstanceState does not trigger connect`() {
        val plainController = Robolectric.buildActivity(CarPlayActivity::class.java)
            .create()
            .start()
            .resume()
        assertTrue(connectCalls.isEmpty())
        plainController.pause().stop().destroy()

        val recreatedIntent = Intent(app, CarPlayActivity::class.java)
            .putExtra(CarPlayActivity.EXTRA_DASH_CONNECT, true)
        val savedState = Bundle().apply { putBoolean("restored", true) }
        val recreatedController = Robolectric.buildActivity(CarPlayActivity::class.java, recreatedIntent)
            .create(savedState)
            .start()
            .resume()
        assertTrue(connectCalls.isEmpty())
        recreatedController.pause().stop().destroy()
    }

    @Test
    fun `cold start defers mg4dash connect until CarPlayService binds`() {
        CarPlayService.controllerHooks = null
        val intent = Intent(app, CarPlayActivity::class.java)
            .putExtra(CarPlayActivity.EXTRA_DASH_CONNECT, true)
        val controller = Robolectric.buildActivity(CarPlayActivity::class.java, intent)
            .create()
            .start()
            .resume()

        // Controller was not ready yet during create/resume.
        assertTrue(connectCalls.isEmpty())

        // Simulate CarPlayService finishing startup and connecting to the activity.
        CarPlayService.controllerHooks = recordingHooks
        val boundConns = shadowOf(app).boundServiceConnections
        assertFalse("CarPlayActivity should have bound CarPlayService", boundConns.isEmpty())
        boundConns.last().onServiceConnected(
            ComponentName(app, CarPlayService::class.java),
            Binder(),
        )

        assertEquals(listOf(true), connectCalls)
        controller.pause().stop().destroy()
    }
}
