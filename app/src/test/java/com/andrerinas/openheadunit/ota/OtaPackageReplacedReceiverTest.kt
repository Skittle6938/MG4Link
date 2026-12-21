package com.andrerinas.openheadunit.ota

import android.app.AlarmManager
import android.app.Application
import android.content.Intent
import com.andrerinas.openheadunit.aap.AapService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class OtaPackageReplacedReceiverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val realEnd = OtaPackageReplacedReceiver.endProcess
    private val realClose = OtaPackageReplacedReceiver.closeSession
    private var ended = 0
    private var closed = 0

    @Before fun setUp() {
        installedAt("/data/app/old/base.apk")
        OtaPackageReplacedReceiver.rememberStartPath(app)
        OtaPackageReplacedReceiver.endProcess = Runnable { ended++ }
        OtaPackageReplacedReceiver.closeSession = OtaPackageReplacedReceiver.SessionCloser { closed++ }
    }

    @After fun tearDown() {
        OtaPackageReplacedReceiver.endProcess = realEnd
        OtaPackageReplacedReceiver.closeSession = realClose
    }

    private fun installedAt(path: String) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!.sourceDir = path
        app.applicationInfo.sourceDir = path
    }

    private fun receive(action: String) = OtaPackageReplacedReceiver().onReceive(app, Intent(action))
    private fun alarm() = shadowOf(app.getSystemService(AlarmManager::class.java)).nextScheduledAlarm

    @Test fun `the process that stayed up during the update ends itself, and the alarm starts the new one`() {
        installedAt("/data/app/new/base.apk")
        receive(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertNull("not from the old code", shadowOf(app).nextStartedService)
        assertNotNull(alarm())
        assertEquals("Android Auto is closed before the process ends", 1, closed)
        assertEquals(0, ended)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(OtaPackageReplacedReceiver.END_OLD_PROCESS_MS))
        assertEquals(1, ended)

        OtaPackageReplacedReceiver.rememberStartPath(app)
        receive(OtaPackageReplacedReceiver.ACTION_FINISH_UPDATE)
        assertEquals(AapService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        receive(OtaPackageReplacedReceiver.ACTION_FINISH_UPDATE)
        assertNull("once only", shadowOf(app).nextStartedService)
    }

    @Test fun `a process started after the update restarts the service at once`() {
        receive(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertNotNull(shadowOf(app).nextStartedService)
        assertNull(alarm())
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, ended)
        assertEquals(0, closed)
    }

    @Test fun `another app cannot ask for the restart`() {
        receive(OtaPackageReplacedReceiver.ACTION_FINISH_UPDATE)
        assertNull(shadowOf(app).nextStartedService)
    }
}
