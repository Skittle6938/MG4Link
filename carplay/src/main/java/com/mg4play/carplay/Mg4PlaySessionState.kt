package com.mg4play.carplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.andrerinas.openheadunit.contract.ProjectionCoexistenceContract

/**
 * Publishes MG4Play's live session phase (`idle`, `connecting`, `connected`) both via signed
 * broadcasts (`com.allgo.carplay.service.SESSION_STATE`) and via the crash-safe
 * `Settings.Global` radio lease (`mg4_projection_owner`) shared with MG4Link.
 */
object Mg4PlaySessionState {

    private const val TAG = "MG4PlayState"

    @Volatile
    var phase: String = ProjectionCoexistenceContract.PHASE_IDLE
        private set

    @Volatile
    var transport: String = ""
        private set

    val connected: Boolean
        get() = phase == ProjectionCoexistenceContract.PHASE_CONNECTED

    @Volatile
    var onUserDisconnectRequested: ((silentYield: Boolean) -> Unit)? = null

    fun extras(phase: String, wireless: Boolean): Bundle {
        val isConnected = phase == ProjectionCoexistenceContract.PHASE_CONNECTED
        return Bundle().apply {
            putBoolean(ProjectionCoexistenceContract.EXTRA_CONNECTED, isConnected)
            putString(ProjectionCoexistenceContract.EXTRA_PHASE, phase)
            putString(
                ProjectionCoexistenceContract.EXTRA_TRANSPORT,
                if (phase == ProjectionCoexistenceContract.PHASE_IDLE) {
                    ""
                } else if (wireless) {
                    ProjectionCoexistenceContract.TRANSPORT_WIRELESS
                } else {
                    ProjectionCoexistenceContract.TRANSPORT_USB
                },
            )
        }
    }

    @Synchronized
    fun publish(context: Context, newPhase: String, wireless: Boolean) {
        val validPhase = when (newPhase) {
            ProjectionCoexistenceContract.PHASE_CONNECTING,
            ProjectionCoexistenceContract.PHASE_CONNECTED,
            -> newPhase
            else -> ProjectionCoexistenceContract.PHASE_IDLE
        }
        val bundle = extras(validPhase, wireless)
        val newTransport = bundle.getString(ProjectionCoexistenceContract.EXTRA_TRANSPORT).orEmpty()
        if (validPhase == phase && newTransport == transport) {
            // Refresh the connecting lease timestamp even when (phase, transport) is unchanged so
            // repeated retries / RFCOMM -> AirPlay handoff never age past CONNECTING_LEASE_TTL_MS,
            // while still deduplicating SESSION_STATE broadcasts.
            if (validPhase == ProjectionCoexistenceContract.PHASE_CONNECTING) {
                ProjectionCoexistenceContract.writeOwnerLease(
                    context,
                    ProjectionCoexistenceContract.PACKAGE_CARPLAY,
                    validPhase,
                )
            }
            return
        }

        phase = validPhase
        transport = newTransport
        Log.i(TAG, "MG4Play phase=$validPhase transport=${newTransport.ifEmpty { "-" }}")

        if (validPhase == ProjectionCoexistenceContract.PHASE_IDLE) {
            ProjectionCoexistenceContract.clearOwnerLeaseIfOwned(
                context,
                ProjectionCoexistenceContract.PACKAGE_CARPLAY,
            )
        } else {
            ProjectionCoexistenceContract.writeOwnerLease(
                context,
                ProjectionCoexistenceContract.PACKAGE_CARPLAY,
                validPhase,
            )
        }
        broadcast(context)
    }

    @Synchronized
    fun broadcast(context: Context) {
        val wireless = transport == ProjectionCoexistenceContract.TRANSPORT_WIRELESS
        context.applicationContext.sendBroadcast(
            Intent(ProjectionCoexistenceContract.ACTION_CARPLAY_SESSION_STATE)
                .putExtras(extras(phase, wireless)),
            ProjectionCoexistenceContract.PERMISSION_CARPLAY_SESSION_STATE,
        )
    }

    /** True when MG4Link currently holds the shared projection lease with a live process. */
    fun isAndroidAutoPeerActive(context: Context): Boolean =
        ProjectionCoexistenceContract.isPeerHoldingLease(
            context,
            ProjectionCoexistenceContract.PACKAGE_CARPLAY,
        )

    /** Asks MG4Link to disconnect cleanly when the driver manually starts CarPlay. */
    fun requestAndroidAutoYield(context: Context) {
        ProjectionCoexistenceContract.requestPeerDisconnect(
            context,
            ProjectionCoexistenceContract.PACKAGE_ANDROID_AUTO,
        )
    }

    @Synchronized
    internal fun resetForTests() {
        phase = ProjectionCoexistenceContract.PHASE_IDLE
        transport = ""
        onUserDisconnectRequested = null
    }
}

/** Answers [ProjectionCoexistenceContract.ACTION_CARPLAY_QUERY_SESSION_STATE] from platform-signed peers. */
class Mg4PlaySessionStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val wireless = Mg4PlaySessionState.transport == ProjectionCoexistenceContract.TRANSPORT_WIRELESS
        val extras = Mg4PlaySessionState.extras(Mg4PlaySessionState.phase, wireless)
        if (isOrderedBroadcast) {
            setResultCode(1)
            setResultExtras(extras)
        } else {
            Mg4PlaySessionState.broadcast(context)
        }
    }
}

/** Handles [ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT] from MG4Link or MG4Dash. */
class Mg4PlayUserDisconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ProjectionCoexistenceContract.ACTION_CARPLAY_USER_DISCONNECT) return
        val silentYield = intent.getBooleanExtra(ProjectionCoexistenceContract.EXTRA_SILENT_YIELD, false)
        Mg4PlaySessionState.onUserDisconnectRequested?.invoke(silentYield)
        Mg4PlaySessionState.publish(context, ProjectionCoexistenceContract.PHASE_IDLE, wireless = false)
    }
}
