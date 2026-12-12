package com.andrerinas.openheadunit.aap.protocol.messages

import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream

/**
 * Sensor type 26, EV trip settings, which Google Maps asks for (read in Android Auto 18.1 and Maps
 * 26.49, 12 Dec 2026). SensorBatch field 26 holds {1: bytes}; Android Auto hands those bytes to Maps,
 * which parses them as {1: settings}. So the settings are wrapped twice, and they are:
 *  1 = minimum battery % when arriving at a charging stop,
 *  2 = battery % aimed for at the final destination,
 *  4 = repeated {3: energy %, 4: displayed %}, a table from the energy left over the capacity to the
 *      percentage the car shows (energy % strictly rising within 0..100, displayed % never falling).
 * In Android Auto Maps uses its own values of 1 and 2 only when set in its hidden partner menu, so
 * the car's win; 0 leaves Maps' default.
 */
class EvTripSettingsEvent(settings: Settings) :
    SensorEvent(Sensors.SensorType.RAW_EV_TRIP_SETTINGS_VALUE,
        Sensors.SensorBatch.newBuilder().addRawEvTripSettings(ByteString.copyFrom(wrap(wrap(encode(settings))))).build()) {

    data class Settings(
        val minChargerArrivalPercent: Int = 0,
        val destinationArrivalPercent: Int = 0,
        /** Pairs of energy % to displayed %. */
        val displayTable: List<Pair<Float, Float>> = emptyList(),
    )

    companion object {
        /** The saved settings; 0 leaves Maps' default. */
        fun saved(settings: com.andrerinas.openheadunit.utils.Settings) = Settings(
            minChargerArrivalPercent = settings.evMinChargerArrivalPercent,
            destinationArrivalPercent = settings.evDestinationArrivalPercent)

        /** Sends the saved settings now, if connected; 0 puts Maps back on its default. */
        fun sendCurrent(context: android.content.Context) {
            val provider = com.andrerinas.openheadunit.App.provide(context)
            val comm = provider.commManager
            if (!comm.isConnected) return
            val s = saved(provider.settings)
            comm.send(EvTripSettingsEvent(s))
            com.andrerinas.openheadunit.utils.AppLog.i("EvTripSettings: sent $s")
        }

        /** Maps' message (fields 1, 2 and 4). */
        fun encode(settings: Settings): ByteArray {
            val out = ByteArrayOutputStream()
            val coded = CodedOutputStream.newInstance(out)
            if (settings.minChargerArrivalPercent != 0) coded.writeInt32(1, settings.minChargerArrivalPercent)
            if (settings.destinationArrivalPercent != 0) coded.writeInt32(2, settings.destinationArrivalPercent)
            for ((energy, shown) in settings.displayTable) {
                val pair = ByteArrayOutputStream()
                CodedOutputStream.newInstance(pair).apply { writeFloat(3, energy); writeFloat(4, shown); flush() }
                coded.writeByteArray(4, pair.toByteArray())
            }
            coded.flush()
            return out.toByteArray()
        }

        /** One wrapper level: {1: bytes} (Android Auto's outside, Maps' inside). */
        private fun wrap(inner: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            CodedOutputStream.newInstance(out).apply { writeByteArray(1, inner); flush() }
            return out.toByteArray()
        }
    }
}
