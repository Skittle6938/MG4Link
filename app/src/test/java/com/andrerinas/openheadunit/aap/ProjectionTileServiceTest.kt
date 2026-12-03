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
