package com.mg4play.carplay

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Process
import android.provider.Settings
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract
import com.evsuite.hardware.saic.SaicCarAudioSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class Mg4PlayFoundationTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        // Robolectric defaults Process.myPid() to 0; Android always assigns a positive PID.
        ShadowProcess.setPid(5151)
    }

    @After
    fun tearDown() {
        Mg4PlaySessionState.resetForTests()
        Settings.Global.putString(
            app.contentResolver,
            ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
            "",
        )
    }

    @Test
    fun `car build replaces stock AllGo CarPlay package with versionCode above 104`() {
        val expectedPkg = if (BuildConfig.FLAVOR == "car") {
            "com.allgo.carplay.service"
        } else {
            "com.allgo.carplay.service.phone"
        }
        assertEquals(expectedPkg, BuildConfig.APPLICATION_ID)
        assertTrue("versionCode must exceed stock AllGo 104", BuildConfig.VERSION_CODE >= 2000)
    }

    @Test
    fun `manifest does not declare USB_DEVICE_ATTACHED so stock RUI owns USB role-switch`() {
        val matches = app.packageManager.queryIntentActivities(
            Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).setPackage(app.packageName),
            0,
        )
        assertTrue(
            "CarPlayActivity must not intercept USB_DEVICE_ATTACHED (handled by com.allgo.rui)",
            matches.isEmpty(),
        )
    }

    @Test
    fun `session state publishes broadcasts, manages shared lease, and honors user disconnect`() {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setProcesses(
            listOf(
                ActivityManager.RunningAppProcessInfo(
                    ProjectionCoexistenceContract.PACKAGE_CARPLAY,
                    Process.myPid(),
                    arrayOf(ProjectionCoexistenceContract.PACKAGE_CARPLAY),
                ),
            ),
        )

        Mg4PlaySessionState.publish(app, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)
        assertFalse(Mg4PlaySessionState.connected)
        assertEquals(ProjectionCoexistenceContract.PHASE_CONNECTING, Mg4PlaySessionState.phase)
        assertTrue(
            ProjectionCoexistenceContract.isPeerHoldingLease(
                app,
                ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
            ),
        )

        Mg4PlaySessionState.publish(app, ProjectionCoexistenceContract.PHASE_CONNECTED, wireless = true)
        assertTrue(Mg4PlaySessionState.connected)
        val lastBroadcast = shadowOf(app).broadcastIntents.last()
        assertEquals(ProjectionCoexistenceContract.ACTION_CARPLAY_SESSION_STATE, lastBroadcast.action)
        assertTrue(lastBroadcast.getBooleanExtra(ProjectionCoexistenceContract.EXTRA_CONNECTED, false))
        assertEquals(
            ProjectionCoexistenceContract.TRANSPORT_WIRELESS,
            lastBroadcast.getStringExtra(ProjectionCoexistenceContract.EXTRA_TRANSPORT),
        )

        val receivedSilentYields = mutableListOf<Boolean>()
        Mg4PlaySessionState.onUserDisconnectRequested = { silentYield ->
            receivedSilentYields += silentYield
        }
        Mg4PlayUserDisconnectReceiver().onReceive(
            app,
            Intent(ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT),
        )
        assertEquals(listOf(false), receivedSilentYields)
        assertEquals(ProjectionCoexistenceContract.PHASE_IDLE, Mg4PlaySessionState.phase)
        assertFalse(
            ProjectionCoexistenceContract.isPeerHoldingLease(
                app,
                ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
            ),
        )

        // EXTRA_SILENT_YIELD=true must be forwarded verbatim for CarPlay -> AA SoftAP handoff.
        Mg4PlayUserDisconnectReceiver().onReceive(
            app,
            Intent(ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT)
                .putExtra(ProjectionCoexistenceContract.EXTRA_SILENT_YIELD, true),
        )
        assertEquals(listOf(false, true), receivedSilentYields)
    }

    @Test
    fun `publish refreshes owner lease timestamp on repeated PHASE_CONNECTING without duplicate broadcasts`() {
        Mg4PlaySessionState.publish(app, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)
        val broadcastCountAfterFirst = shadowOf(app).broadcastIntents.count {
            it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_SESSION_STATE
        }
        val firstRaw = Settings.Global.getString(
            app.contentResolver,
            ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
        )
        val firstLease = ProjectionCoexistenceContract.parseOwnerLease(firstRaw)!!

        // Advance Robolectric uptime clock and re-publish identical (PHASE_CONNECTING, wireless=true).
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(45))
        Mg4PlaySessionState.publish(app, ProjectionCoexistenceContract.PHASE_CONNECTING, wireless = true)

        val broadcastCountAfterSecond = shadowOf(app).broadcastIntents.count {
            it.action == ProjectionCoexistenceContract.ACTION_CARPLAY_SESSION_STATE
        }
        assertEquals(
            "Duplicate SESSION_STATE broadcast must still be suppressed",
            broadcastCountAfterFirst,
            broadcastCountAfterSecond,
        )
        val refreshedRaw = Settings.Global.getString(
            app.contentResolver,
            ProjectionCoexistenceContract.GLOBAL_PROJECTION_OWNER,
        )
        val refreshedLease = ProjectionCoexistenceContract.parseOwnerLease(refreshedRaw)!!
        assertTrue(
            "PHASE_CONNECTING owner lease timestamp must refresh on repeated publishes",
            refreshedLease.elapsedRealtimeMs > firstLease.elapsedRealtimeMs,
        )
    }

    @Test
    fun `detects live MG4Link peer lease and sends silent-yield broadcast`() {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setProcesses(
            listOf(
                ActivityManager.RunningAppProcessInfo(
                    ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
                    3131,
                    arrayOf(ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO),
                ),
            ),
        )
        assertTrue(
            ProjectionCoexistenceContract.writeOwnerLease(
                app,
                ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
                ProjectionCoexistenceContract.PHASE_CONNECTED,
                pid = 3131,
            ),
        )
        assertTrue(Mg4PlaySessionState.isAndroidAutoPeerActive(app))

        Mg4PlaySessionState.requestAndroidAutoYield(app)
        val sent = shadowOf(app).broadcastIntents.last()
        assertEquals(ProjectionCoexistenceContract.ACTION_AA_USER_DISCONNECT, sent.action)
        assertEquals(ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO, sent.`package`)
        assertTrue(sent.getBooleanExtra(ProjectionCoexistenceContract.EXTRA_SILENT_YIELD, false))
        assertEquals(50, SaicCarAudioSource.SRC_CARPLAY)
    }
}
