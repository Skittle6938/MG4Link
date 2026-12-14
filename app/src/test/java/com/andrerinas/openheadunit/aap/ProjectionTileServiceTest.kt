package com.andrerinas.openheadunit.aap

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #82: the binder contract other apps use to lend a surface for the projection. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ProjectionTileServiceTest {

    private val binder = Robolectric.buildService(ProjectionTileService::class.java).create().get().onBind(null)

    private fun call(code: Int, descriptor: String = ProjectionTileService.DESCRIPTOR, body: (Parcel) -> Unit = {}): Pair<Boolean, Int?> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            body(data)
            data.setDataPosition(0)
            val handled = binder.transact(code, data, reply, 0)
            reply.setDataPosition(0)
            return handled to if (handled && reply.dataSize() >= 4) reply.readInt() else null
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    /**
     * #107: MG4 Dash or any other app that declares the tile's permission, granted or not (an app
     * installed before MG4Link does not get it on Android 9), but not MG4Link itself.
     */
    @Test fun `any enabled app that declares the permission can lend the tile`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        fun install(name: String, enabled: Boolean = true, declares: Boolean = true) = org.robolectric.Shadows.shadowOf(pm).installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = name
                applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = name; this.enabled = enabled }
                requestedPermissions = arrayOf(if (declares) ProjectionTileService.PERMISSION else "android.permission.INTERNET")
                requestedPermissionsFlags = intArrayOf(0)
            })
        assertFalse(ProjectionTileService.lenderInstalled(pm, app.packageName))
        install("com.example.other", declares = false)
        assertFalse(ProjectionTileService.lenderInstalled(pm, app.packageName))
        install("com.example.disabled", enabled = false)
        assertFalse(ProjectionTileService.lenderInstalled(pm, app.packageName))
        install("com.example.launcher")
        assertTrue(ProjectionTileService.lenderInstalled(pm, app.packageName))
        // MG4Link itself is no lender.
        assertFalse(ProjectionTileService.lenderInstalled(pm, "com.example.launcher"))
    }

    @Test fun `the call codes are the published ones`() {
        assertEquals(1, ProjectionTileService.TX_ATTACH)
        assertEquals(2, ProjectionTileService.TX_DETACH)
        assertEquals(1, ProjectionTileService.CB_STATE)
        assertEquals("com.allgo.app.androidauto.IProjectionTile", ProjectionTileService.DESCRIPTOR)
        assertEquals("com.allgo.app.androidauto.permission.PROJECTION_TILE", ProjectionTileService.PERMISSION)
    }

    @Test fun `an attach without a surface is refused and says not showing, then gives a reason`() {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ProjectionTileService.DESCRIPTOR)
            data.writeInt(0); data.writeStrongBinder(null)
            data.setDataPosition(0)
            assertTrue(binder.transact(ProjectionTileService.TX_ATTACH, data, reply, 0))
            reply.setDataPosition(0)
            assertEquals(0, reply.readInt())
            // The reason follows (MG4Dash #164): an int, one of the contract's.
            assertTrue(reply.dataAvail() >= 4)
            assertTrue(reply.readInt() in 0..3)
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    @Test fun `detach always answers, even with nothing attached`() {
        val (handled, state) = call(ProjectionTileService.TX_DETACH)
        assertTrue(handled)
        assertEquals(0, state)
    }

    @Test fun `unknown codes are not handled`() {
        assertFalse(call(99).first)
    }
}
