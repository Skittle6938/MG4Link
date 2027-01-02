package com.mg4play.carplay.hud

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.Surface
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.hud.CarPlayClusterStreamRouter.BlitHandle
import com.mg4play.carplay.settings.Mg4PlaySettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CarPlayProjectionTileServiceTest {

    private lateinit var app: Application
    private lateinit var settings: Mg4PlaySettings
    private lateinit var binder: IBinder

    private var fakeClockMs = 10_000L

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        CarPlayProjectionTileService.resetForTests()
        fakeClockMs = 10_000L
        CarPlayProjectionTileService.setClockForTests { fakeClockMs }
        settings = Mg4PlaySettings(app, clusterVideoOffProvider = { false })
        val service = Robolectric.buildService(CarPlayProjectionTileService::class.java).create().get()
        binder = service.onBind(Intent(CarPlayProjectionTileService.ACTION))
    }

    @After
    fun tearDown() {
        CarPlayProjectionTileService.resetForTests()
        ShadowBinder.setCallingUid(android.os.Process.myUid())
        // Restore FirmwareInfo cache to UNKNOWN so other tests stay isolated.
        FirmwareInfo.forceGeneration(app, FirmwareInfo.Gen.UNKNOWN)
        app.getSharedPreferences("ev_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun constantsAndManifest_matchFrozenWireContractByteForByte() {
        assertEquals("com.allgo.carplay.service.PROJECTION_TILE", CarPlayProjectionTileService.ACTION)
        assertEquals("com.allgo.carplay.service.IProjectionTile", CarPlayProjectionTileService.DESCRIPTOR)
        assertEquals("com.allgo.carplay.service.IProjectionTileClient", CarPlayProjectionTileService.CLIENT_DESCRIPTOR)
        assertEquals(1, CarPlayProjectionTileService.TX_ATTACH)
        assertEquals(2, CarPlayProjectionTileService.TX_DETACH)
        assertEquals(1, CarPlayProjectionTileService.CB_STATE)
        assertEquals(0, CarPlayProjectionTileService.REASON_NONE)
        assertEquals(1, CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER)
        assertEquals(2, CarPlayProjectionTileService.REASON_MAP_OFF)
        assertEquals(3, CarPlayProjectionTileService.REASON_NO_MAP)

        // Verify manifest declares exported service with PROJECTION_TILE action and NO binding permission.
        val resolved = app.packageManager.queryIntentServices(
            Intent(CarPlayProjectionTileService.ACTION),
            0,
        )
        val match = resolved.firstOrNull { it.serviceInfo.name == CarPlayProjectionTileService::class.java.name }
        assertNotNull("CarPlayProjectionTileService must be declared in AndroidManifest.xml", match)
        assertTrue(match!!.serviceInfo.exported)
        assertNull("Binding must require no permission", match.serviceInfo.permission)
    }

    @Test
    fun lenderInstalled_acceptsAndroidAutoOrCarPlayPermissionOnEnabledExternalPackagesOnly() {
        val pm = app.packageManager
        fun install(pkg: String, enabled: Boolean = true, perms: Array<String>) {
            Shadows.shadowOf(pm).installPackage(
                PackageInfo().apply {
                    packageName = pkg
                    applicationInfo = ApplicationInfo().apply {
                        packageName = pkg
                        this.enabled = enabled
                    }
                    requestedPermissions = perms
                    requestedPermissionsFlags = IntArray(perms.size)
                },
            )
        }

        assertFalse(CarPlayProjectionTileService.lenderInstalled(pm, app.packageName))
        install("com.example.unrelated", perms = arrayOf("android.permission.INTERNET"))
        assertFalse(CarPlayProjectionTileService.lenderInstalled(pm, app.packageName))
        install("com.example.disabled", enabled = false, perms = arrayOf(CarPlayProjectionTileService.PERMISSION_ANDROID_AUTO))
        assertFalse(CarPlayProjectionTileService.lenderInstalled(pm, app.packageName))

        // MG4Dash declares MG4Link's existing PROJECTION_TILE permission.
        install("app.mg4dash", perms = arrayOf(CarPlayProjectionTileService.PERMISSION_ANDROID_AUTO))
        assertTrue(CarPlayProjectionTileService.lenderInstalled(pm, app.packageName))
        // Own package is never a lender.
        assertFalse(CarPlayProjectionTileService.lenderInstalled(pm, "app.mg4dash"))

        // CarPlay-specific permission is also accepted.
        install("com.example.carplaydash", perms = arrayOf(CarPlayProjectionTileService.PERMISSION_CARPLAY))
        assertTrue(CarPlayProjectionTileService.lenderInstalled(pm, "app.mg4dash"))
    }

    @Test
    fun mapTargetDefaults_reflectSwi69VsSwi68ViaFirmwareInfo() {
        FirmwareInfo.forceGeneration(app, FirmwareInfo.Gen.SWI69)
        assertEquals(Mg4PlaySettings.MapTarget.DASH, Mg4PlaySettings(app).mapTarget)

        FirmwareInfo.forceGeneration(app, FirmwareInfo.Gen.SWI68)
        assertEquals(Mg4PlaySettings.MapTarget.CLUSTER, Mg4PlaySettings(app).mapTarget)

        // Explicit user choice persists even on SWI69.
        val s = Mg4PlaySettings(app)
        s.mapTarget = Mg4PlaySettings.MapTarget.CLUSTER
        FirmwareInfo.forceGeneration(app, FirmwareInfo.Gen.SWI69)
        assertEquals(Mg4PlaySettings.MapTarget.CLUSTER, Mg4PlaySettings(app).mapTarget)
    }

    @Test
    fun attachWithoutSurfaceAndUnknownCode_matchRawProtocol() {
        settings.clusterMapEnabled = false
        val router = CarPlayClusterStreamRouter()
        CarPlayProjectionTileService.attachController(app, settings, router)

        val (handled, showing, reason) = transactAttachRaw(surface = null, client = null, width = 0, height = 0)
        assertTrue(handled)
        assertEquals(0, showing)
        assertEquals(CarPlayProjectionTileService.REASON_MAP_OFF, reason)

        // Detach with nothing attached returns raw int 0.
        assertEquals(0, transactDetach())

        // Unknown transaction code is unhandled.
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayProjectionTileService.DESCRIPTOR)
            data.setDataPosition(0)
            assertFalse(binder.transact(99, data, reply, 0))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun fullBinderRoundTrip_attachPersistsSizeStreamsFramesEnforcesUidAndDetachesSynchronously() {
        val visibleEvents = mutableListOf<Boolean>()
        var onShownCb: ((Surface?) -> Unit)? = null
        var fakeBlit: TestBlit? = null
        var lastAttachedSurface: Surface? = null

        val router = CarPlayClusterStreamRouter(
            onConsumerVisible = { visibleEvents += it },
            onFrameStateChanged = { showing, w, h, surf ->
                CarPlayProjectionTileService.onBlitFrameState(showing, w, h, surf)
            },
            onStreamStateChanged = { active ->
                CarPlayProjectionTileService.onStreamStateChanged(active)
            },
            blitFactory = { _, _, _, _, onShown ->
                onShownCb = onShown
                TestBlit { s -> lastAttachedSurface = s }.also { fakeBlit = it }
            },
        )
        settings.clusterMapEnabled = true
        settings.mapTarget = Mg4PlaySettings.MapTarget.CLUSTER
        CarPlayProjectionTileService.attachController(app, settings, router)

        val clientCallbacks = mutableListOf<CbState>()
        val client = recordingClient(clientCallbacks)
        val holderUid = 10_200
        val otherUid = 10_999

        val tex1 = SurfaceTexture(10)
        val surf1 = Surface(tex1)
        val tex2 = SurfaceTexture(11)
        val surf2 = Surface(tex2)
        try {
            // 1. Attach while target is CLUSTER -> replies (0, REASON_MAP_ON_CLUSTER) & persists size.
            ShadowBinder.setCallingUid(holderUid)
            val (handled1, shown1, reason1) = transactAttachRaw(surf1, client, width = 640, height = 400)
            assertTrue(handled1)
            assertEquals(0, shown1)
            assertEquals(CarPlayProjectionTileService.REASON_MAP_ON_CLUSTER, reason1)
            assertEquals(640, settings.tileWidth)
            assertEquals(400, settings.tileHeight)

            // 2. Switch target to DASH -> CB_STATE notifies (0, 0, 0, REASON_NONE).
            settings.mapTarget = Mg4PlaySettings.MapTarget.DASH
            CarPlayProjectionTileService.onSettingsChanged()
            assertEquals(
                listOf(CbState(showing = false, width = 0, height = 0, reason = CarPlayProjectionTileService.REASON_NONE)),
                clientCallbacks,
            )

            // 3. Session declares tile, 8_000 ms pass with no picture -> CB_STATE notifies REASON_NO_MAP.
            CarPlayProjectionTileService.onSessionDeclared(forTile = true, width = 640, height = 400)
            fakeClockMs += CarPlayProjectionTilePolicy.MAP_WAIT_MS
            CarPlayProjectionTileService.fireNoMapCheckForTests()
            assertEquals(
                CbState(showing = false, width = 0, height = 0, reason = CarPlayProjectionTileService.REASON_NO_MAP),
                clientCallbacks.last(),
            )

            // 3b. If RECORD (onSessionActive) completes after a slow handshake, REASON_NO_MAP clears back to NONE.
            CarPlayProjectionTileService.onSessionActive()
            assertEquals(
                CbState(showing = false, width = 0, height = 0, reason = CarPlayProjectionTileService.REASON_NONE),
                clientCallbacks.last(),
            )

            // 4. Stream 111 opens and first frame renders -> CB_STATE fires (1, 640, 400, REASON_NONE).
            router.startStream(640, 400, onCluster = false, edgeFade = false) {}
            assertTrue(visibleEvents.last())
            assertNotNull(lastAttachedSurface)
            fakeBlit!!.hasFrame = true
            onShownCb!!.invoke(lastAttachedSurface)
            assertEquals(
                CbState(showing = true, width = 640, height = 400, reason = CarPlayProjectionTileService.REASON_NONE),
                clientCallbacks.last(),
            )

            // 5. Detach from ANOTHER uid is ignored; clearOutput is NOT called.
            ShadowBinder.setCallingUid(otherUid)
            assertEquals(0, transactDetach())
            assertEquals(0, fakeBlit.clearOutputCalls)
            assertTrue(CarPlayProjectionTileService.hasAttachedClient)

            // 6. Detach from HOLDER uid calls clearOutput() synchronously BEFORE returning!
            ShadowBinder.setCallingUid(holderUid)
            assertEquals(0, transactDetach())
            assertEquals(1, fakeBlit.clearOutputCalls)
            assertFalse(CarPlayProjectionTileService.hasAttachedClient)
            assertFalse(visibleEvents.last())

            // 7. Re-attach while stream already has a frame -> replies immediately with (1, REASON_NONE)!
            val (handled2, shown2, reason2) = transactAttachRaw(surf2, client, width = 640, height = 400)
            assertTrue(handled2)
            assertEquals(1, shown2)
            assertEquals(CarPlayProjectionTileService.REASON_NONE, reason2)

            // 8. Session ends -> CB_STATE fires (0, 0, 0, REASON_NONE).
            router.stopStream {}
            CarPlayProjectionTileService.onSessionEnded()
            assertEquals(
                CbState(showing = false, width = 0, height = 0, reason = CarPlayProjectionTileService.REASON_NONE),
                clientCallbacks.last(),
            )
        } finally {
            surf1.release()
            tex1.release()
            surf2.release()
            tex2.release()
            fakeBlit?.releaseInput()
        }
    }

    @Test
    fun attachWithoutSizeTail_preservesSavedSizeAndReplacementDetachesPreviousHolder() {
        var fakeBlit: TestBlit? = null
        val router = CarPlayClusterStreamRouter(
            onFrameStateChanged = { showing, w, h, surf ->
                CarPlayProjectionTileService.onBlitFrameState(showing, w, h, surf)
            },
            onStreamStateChanged = { active ->
                CarPlayProjectionTileService.onStreamStateChanged(active)
            },
            blitFactory = { _, _, _, _, _ ->
                TestBlit {}.also { fakeBlit = it }
            },
        )
        settings.clusterMapEnabled = true
        settings.mapTarget = Mg4PlaySettings.MapTarget.DASH
        settings.setTileSize(720, 480)
        CarPlayProjectionTileService.attachController(app, settings, router)
        CarPlayProjectionTileService.onSessionDeclared(forTile = true, width = 720, height = 480)
        router.startStream(720, 480, onCluster = false, edgeFade = false) {}
        val blit = fakeBlit!!
        blit.hasFrame = true

        val texA = SurfaceTexture(20)
        val surfA = Surface(texA)
        val texB = SurfaceTexture(21)
        val surfB = Surface(texB)
        val cbA = mutableListOf<CbState>()
        val cbB = mutableListOf<CbState>()
        try {
            // App A attaches WITHOUT optional 8-byte width/height tail -> keeps previously saved 720x480.
            ShadowBinder.setCallingUid(10_100)
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CarPlayProjectionTileService.DESCRIPTOR)
                data.writeInt(1)
                surfA.writeToParcel(data, 0)
                data.writeStrongBinder(recordingClient(cbA))
                data.setDataPosition(0)
                assertTrue(binder.transact(CarPlayProjectionTileService.TX_ATTACH, data, reply, 0))
                reply.setDataPosition(0)
                assertEquals(1, reply.readInt())
                assertEquals(CarPlayProjectionTileService.REASON_NONE, reply.readInt())
            } finally {
                data.recycle()
                reply.recycle()
            }
            assertEquals(720, settings.tileWidth)
            assertEquals(480, settings.tileHeight)

            // App B attaches directly, replacing App A -> synchronously clears App A's output first.
            ShadowBinder.setCallingUid(10_200)
            val (handledB, shownB, reasonB) = transactAttachRaw(surfB, recordingClient(cbB), width = 800, height = 480)
            assertTrue(handledB)
            assertEquals(1, shownB)
            assertEquals(CarPlayProjectionTileService.REASON_NONE, reasonB)
            assertEquals(1, blit.clearOutputCalls)
            assertEquals(800, settings.tileWidth)
            assertEquals(480, settings.tileHeight)

            // Late detach from evicted App A does NOT cut App B's tile.
            ShadowBinder.setCallingUid(10_100)
            assertEquals(0, transactDetach())
            assertEquals(1, blit.clearOutputCalls)
            assertTrue(CarPlayProjectionTileService.hasAttachedClient)
        } finally {
            surfA.release()
            texA.release()
            surfB.release()
            texB.release()
            blit.releaseInput()
        }
    }

    @Test
    fun attach_returnsShownNowZeroAndCallsClearOutputOnEglAttachFailureOrTimeoutRollback() {
        val visibleEvents = mutableListOf<Boolean>()
        var fakeBlit: TestBlit? = null
        val router = CarPlayClusterStreamRouter(
            onConsumerVisible = { visibleEvents += it },
            onFrameStateChanged = { showing, w, h, surf ->
                CarPlayProjectionTileService.onBlitFrameState(showing, w, h, surf)
            },
            onStreamStateChanged = { active ->
                CarPlayProjectionTileService.onStreamStateChanged(active)
            },
            blitFactory = { _, _, _, _, _ ->
                TestBlit(onOutput = {}, attachSucceeds = false).also { fakeBlit = it }
            },
        )
        settings.clusterMapEnabled = true
        settings.mapTarget = Mg4PlaySettings.MapTarget.DASH
        CarPlayProjectionTileService.attachController(app, settings, router)
        CarPlayProjectionTileService.onSessionDeclared(forTile = true, width = 640, height = 400)
        router.startStream(640, 400, onCluster = false, edgeFade = false) {}
        val blit = fakeBlit!!
        blit.hasFrame = true

        val tex = SurfaceTexture(33)
        val surf = Surface(tex)
        val callbacks = mutableListOf<CbState>()
        try {
            ShadowBinder.setCallingUid(10_300)
            val (handled, shownNow, reason) = transactAttachRaw(surf, recordingClient(callbacks), 640, 400)
            assertTrue(handled)
            assertEquals("Failed/timed-out EGL attachWindow must NOT report shownNow=1", 0, shownNow)
            assertEquals(CarPlayProjectionTileService.REASON_NONE, reason)
            assertFalse("Router must roll back failed EGL output attach", router.hasActiveOutput)
            assertEquals(
                "Router rollback must call clearOutput() so no orphaned EGLSurface remains",
                1,
                blit.clearOutputCalls,
            )
            assertTrue("Consumer visible must not be reported on failed/timed-out attach", visibleEvents.isEmpty())
        } finally {
            surf.release()
            tex.release()
            blit.releaseInput()
        }
    }

    @Test
    fun midStreamSwapFailure_notifiesRouterInvisibleAndClearsTileShowingState() {
        val visibleEvents = mutableListOf<Boolean>()
        var fakeBlit: TestBlit? = null
        var onShownCb: ((Surface?) -> Unit)? = null
        var attachedSurface: Surface? = null
        val router = CarPlayClusterStreamRouter(
            onConsumerVisible = { visibleEvents += it },
            onFrameStateChanged = { showing, w, h, surf ->
                CarPlayProjectionTileService.onBlitFrameState(showing, w, h, surf)
            },
            onStreamStateChanged = { active ->
                CarPlayProjectionTileService.onStreamStateChanged(active)
            },
            blitFactory = { _, _, _, _, onShown ->
                onShownCb = onShown
                TestBlit(attachSucceeds = true) { s -> attachedSurface = s }.also { fakeBlit = it }
            },
        )
        settings.clusterMapEnabled = true
        settings.mapTarget = Mg4PlaySettings.MapTarget.DASH
        CarPlayProjectionTileService.attachController(app, settings, router)
        CarPlayProjectionTileService.onSessionDeclared(forTile = true, width = 640, height = 400)
        router.startStream(640, 400, onCluster = false, edgeFade = false) {}
        val blit = fakeBlit!!

        val tex = SurfaceTexture(34)
        val surf = Surface(tex)
        val callbacks = mutableListOf<CbState>()
        try {
            ShadowBinder.setCallingUid(10_301)
            val (handled, shownNow, _) = transactAttachRaw(surf, recordingClient(callbacks), 640, 400)
            assertTrue(handled)
            assertEquals(0, shownNow)
            assertTrue(router.hasActiveOutput)
            assertEquals(listOf(true), visibleEvents)
            val unparcelled = attachedSurface
            assertNotNull(unparcelled)

            blit.hasFrame = true
            onShownCb!!.invoke(unparcelled)
            assertEquals(
                CbState(showing = true, width = 640, height = 400, reason = CarPlayProjectionTileService.REASON_NONE),
                callbacks.last(),
            )

            // Simulate mid-stream eglSwapBuffers failure invoking onAttachFailed -> router detaches
            // cleanly and tile client is notified showing=false once main-thread routeTile() runs.
            blit.attachSucceeds = false
            router.notifyAttachFailedForTests(unparcelled!!)
            assertFalse(router.hasActiveOutput)
            assertEquals(listOf(true, false), visibleEvents)
            Shadows.shadowOf(app.mainLooper).idle()
            assertEquals(
                CbState(showing = false, width = 0, height = 0, reason = CarPlayProjectionTileService.REASON_NONE),
                callbacks.last(),
            )
        } finally {
            surf.release()
            tex.release()
            blit.releaseInput()
        }
    }

    private data class CbState(val showing: Boolean, val width: Int, val height: Int, val reason: Int)

    private fun recordingClient(out: MutableList<CbState>): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != CarPlayProjectionTileService.CB_STATE) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CarPlayProjectionTileService.CLIENT_DESCRIPTOR)
            val showing = data.readInt() != 0
            val width = data.readInt()
            val height = data.readInt()
            val reason = data.readInt()
            out += CbState(showing, width, height, reason)
            return true
        }
    }

    private fun transactAttachRaw(
        surface: Surface?,
        client: IBinder?,
        width: Int,
        height: Int,
    ): Triple<Boolean, Int, Int> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayProjectionTileService.DESCRIPTOR)
            if (surface != null) {
                data.writeInt(1)
                surface.writeToParcel(data, 0)
            } else {
                data.writeInt(0)
            }
            data.writeStrongBinder(client)
            data.writeInt(width)
            data.writeInt(height)
            data.setDataPosition(0)
            val handled = binder.transact(CarPlayProjectionTileService.TX_ATTACH, data, reply, 0)
            reply.setDataPosition(0)
            val shown = reply.readInt()
            val reason = reply.readInt()
            return Triple(handled, shown, reason)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactDetach(): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CarPlayProjectionTileService.DESCRIPTOR)
            data.setDataPosition(0)
            assertTrue(binder.transact(CarPlayProjectionTileService.TX_DETACH, data, reply, 0))
            reply.setDataPosition(0)
            return reply.readInt()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private class TestBlit(
        var attachSucceeds: Boolean = true,
        private val onOutput: (Surface) -> Unit,
    ) : BlitHandle {
        private val inputTexture = SurfaceTexture(77)
        private val inputSurface = Surface(inputTexture)
        override var hasFrame: Boolean = false
        var clearOutputCalls: Int = 0
        private var attached: Surface? = null

        override fun start(): Surface = inputSurface

        override fun setOutput(surface: Surface): Boolean {
            onOutput(surface)
            if (!attachSucceeds) {
                attached = null
                return false
            }
            attached = surface
            return hasFrame
        }

        override fun isOutputAttached(surface: Surface): Boolean =
            attachSucceeds && attached === surface

        override fun clearOutput() {
            attached = null
            clearOutputCalls++
        }

        override fun updateMask(cornerRadius: Float, edgeFade: Float) = Unit

        override fun release() = Unit

        fun releaseInput() {
            inputSurface.release()
            inputTexture.release()
        }
    }
}
