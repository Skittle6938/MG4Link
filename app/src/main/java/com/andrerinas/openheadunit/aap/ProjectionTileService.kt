package com.andrerinas.openheadunit.aap

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.Surface
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Lets an app holding [PERMISSION] (signature) lend MG4Link a surface for the Android Auto picture,
 * shown there while MG4Link's own projection screen is not in front: a map tile on a home screen
 * (#82). Back on the projection screen the picture leaves the tile; leaving it again brings it back.
 *
 * Plain binder calls, no AIDL, on [DESCRIPTOR]:
 * - [TX_ATTACH] (synchronous): an int 1 then the Surface (Surface.writeToParcel), then a client
 *   binder. Replies with an int, 1 when the picture is on the tile now, 0 when it will come once
 *   the projection screen is left. The client binder gets [CB_STATE] (one-way: showing 0/1, video
 *   width, video height) on every change, and its death takes the surface back.
 * - [TX_DETACH] (synchronous): takes the surface back. Once it returns nothing renders on it any
 *   more: call it from SurfaceHolder.Callback.surfaceDestroyed, before returning.
 *
 * One tile at a time: a new attach replaces the previous one.
 */
class ProjectionTileService : Service() {

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TX_ATTACH && code != TX_DETACH) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                TX_ATTACH -> {
                    val surface = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                    val client = data.readStrongBinder()
                    if (surface == null || !surface.isValid) {
                        reply?.writeInt(0)
                        return true
                    }
                    attach(surface, client)
                    reply?.writeInt(if (showing) 1 else 0)
                }
                TX_DETACH -> {
                    detach("detached by the app")
                    reply?.writeInt(0)
                }
            }
            return true
        }
    }

    companion object {
        const val PERMISSION = "com.allgo.app.androidauto.permission.PROJECTION_TILE"
        const val DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTile"
        const val TX_ATTACH = IBinder.FIRST_CALL_TRANSACTION
        const val TX_DETACH = IBinder.FIRST_CALL_TRANSACTION + 1
        const val CB_DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTileClient"
        const val CB_STATE = IBinder.FIRST_CALL_TRANSACTION

        private val lock = Any()
        private var client: IBinder? = null
        private var deathRecipient: IBinder.DeathRecipient? = null
        @Volatile private var showing = false

        private fun decoder() = App.instance?.let { App.provide(it).videoDecoder }

        private fun attach(surface: Surface, newClient: IBinder?) {
            val decoder = decoder() ?: return
            synchronized(lock) {
                unlink()
                client = newClient
                deathRecipient = newClient?.let { binder ->
                    IBinder.DeathRecipient { detach("the app holding the tile died") }.also {
                        runCatching { binder.linkToDeath(it, 0) }
                    }
                }
            }
            decoder.tileListener = { on, width, height -> notify(on, width, height) }
            AppLog.i("ProjectionTile: surface lent by another app (#82)")
            decoder.setTile(surface)
        }

        private fun detach(why: String) {
            val decoder = decoder()
            synchronized(lock) { unlink(); client = null }
            decoder?.setTile(null)
            showing = false
            AppLog.i("ProjectionTile: surface taken back ($why) (#82)")
        }

        private fun unlink() {
            val c = client ?: return
            deathRecipient?.let { runCatching { c.unlinkToDeath(it, 0) } }
            deathRecipient = null
        }

        private fun notify(on: Boolean, width: Int, height: Int) {
            showing = on
            val c = synchronized(lock) { client } ?: return
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(CB_DESCRIPTOR)
                data.writeInt(if (on) 1 else 0)
                data.writeInt(width)
                data.writeInt(height)
                c.transact(CB_STATE, data, null, IBinder.FLAG_ONEWAY)
            } catch (e: Exception) {
                AppLog.w("ProjectionTile: could not tell the app: ${e.message}")
            } finally {
                data.recycle()
            }
        }
    }
}
