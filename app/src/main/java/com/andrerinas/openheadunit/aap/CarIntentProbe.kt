package com.andrerinas.openheadunit.aap

import android.content.Context
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Car intents, for a test on the car: Android Auto 18.1 lets the car ask for a navigation to a
 * destination given as a URI (Service field 18, then a [Control.CarIntent] on that channel). Android
 * Auto turns it into an android.intent.action.NAVIGATE intent and starts it like the assistant does,
 * but only when Google's server flag AdasRouteInfoFeature__car_intent_enabled is on for the phone.
 *
 * Declared only while the Settings.Global key [TEST_KEY] is 1; sent from adb through
 * AdbVideoTestReceiver (--es carIntent <uri>).
 */
object CarIntentProbe {
    /** First channel id after the cluster display (14) and its input (15). */
    const val CHANNEL = 16

    /** Settings.Global key that declares the service from the next connection (1 = on). */
    const val TEST_KEY = "mg4link_test_car_intent"

    /** Android Auto reads any message type on this channel as a CarIntent; the first service type. */
    private const val MESSAGE_TYPE = 0x8001

    const val TYPE_NAVIGATE = 1

    /** The service was declared for the current connection. */
    @Volatile var declared = false
        private set

    /** The phone opened the service's channel, so Android Auto made an endpoint for it. */
    @Volatile var opened = false
        private set

    fun enabled(context: Context): Boolean =
        android.provider.Settings.Global.getInt(context.contentResolver, TEST_KEY, 0) == 1

    fun declare(services: MutableList<Control.Service>, enabled: Boolean) {
        declared = enabled
        opened = false
        currentDestinations = emptyList()
        savedDestinations = null
        if (!enabled) return
        AppLog.i("CarIntent: service declared on channel $CHANNEL")
        services.add(Control.Service.newBuilder()
            .setId(CHANNEL)
            .setCarIntentService(Control.Service.CarIntentService.getDefaultInstance())
            .build())
    }

    /**
     * The phone's destination lines (name then address for each stop), in memory only and never
     * logged: log files are posted on GitHub. Kept from the first test destination on, so that the
     * test can put the route back the way it was.
     */
    @Volatile private var currentDestinations: List<String> = emptyList()
    @Volatile private var savedDestinations: List<String>? = null

    fun onNavigationState(lines: List<String>) {
        if (!declared || lines == currentDestinations) return
        currentDestinations = lines
        savedDestinations?.let { AppLog.i("CarIntent: the phone's route changed (${describe()})") }
    }

    /** Keeps the route the phone follows before the first test destination of the connection. */
    fun saveRouteOnce() {
        if (savedDestinations == null) savedDestinations = currentDestinations
    }

    /** The final destination kept before the test, as text for Maps' search. */
    fun savedFinalDestination(): String? = savedDestinations?.let(::finalDestination)

    /**
     * The final destination's lines as text. Maps names a stop then gives its address, but some
     * stops come with one line only, so an odd count means the last line stands alone:
     * "Aire de l'Exemple | A6, km 100 | 1 rue de l'Exemple, 75000 Ville".
     */
    fun finalDestination(lines: List<String>): String? =
        lines.takeLast(if (lines.size % 2 == 1) 1 else 2).filter { it.isNotBlank() }
            .joinToString(", ").takeIf { it.isNotEmpty() }

    /** How the route compares with the one kept before the test, without saying where it goes. */
    fun describe(): String {
        val saved = savedDestinations
        val sameFinal = saved != null && finalDestination(currentDestinations) == finalDestination(saved)
        return "lines=${currentDestinations.size}, same route=${currentDestinations == saved}, same final destination=$sameFinal"
    }

    fun onChannelOpened() {
        opened = true
        AppLog.i("CarIntent: the phone opened channel $CHANNEL")
    }

    /** Asks the phone to navigate to [uri], for instance geo:48.8584,2.2945 or google.navigation:q=... */
    fun navigate(uri: String): AapMessage = AapMessage(CHANNEL, MESSAGE_TYPE,
        Control.CarIntent.newBuilder().setType(TYPE_NAVIGATE).setMetadata(uri).build())
}
