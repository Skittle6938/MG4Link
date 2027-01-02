package com.mg4play.carplay.session

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Base64
import android.util.Log
import com.mg4play.carplay.protocol.airplay.AirPlayIdentity
import com.mg4play.carplay.protocol.airplay.PairingStore
import java.security.SecureRandom
import java.util.Locale

/**
 * Direct-Boot-safe persistent store for MG4Play's long-term AirPlay Ed25519 identity, device ID
 * MAC, and paired controller public keys so paired iPhones reconnect without re-pairing.
 */
class Mg4IdentityStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = runCatching {
        appContext.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrElse {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    fun loadOrCreateIdentity(): AirPlayIdentity {
        val privB64 = prefs.getString(KEY_PRIV, null)
        val pubB64 = prefs.getString(KEY_PUB, null)
        val pairingId = prefs.getString(KEY_PAIRING_ID, null)
        if (!privB64.isNullOrBlank() && !pubB64.isNullOrBlank() && !pairingId.isNullOrBlank()) {
            val priv = runCatching { Base64.decode(privB64, Base64.NO_WRAP) }.getOrNull()
            val pub = runCatching { Base64.decode(pubB64, Base64.NO_WRAP) }.getOrNull()
            if (priv != null && priv.size == 32 && pub != null && pub.size == 32) {
                return AirPlayIdentity(priv, pub, pairingId)
            }
        }
        val generated = AirPlayIdentity.generate()
        prefs.edit()
            .putString(KEY_PRIV, Base64.encodeToString(generated.privateKey, Base64.NO_WRAP))
            .putString(KEY_PUB, Base64.encodeToString(generated.publicKey, Base64.NO_WRAP))
            .putString(KEY_PAIRING_ID, generated.pairingId)
            .apply()
        return generated
    }

    @Synchronized
    fun loadOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        val existingIsFallback = prefs.getBoolean(KEY_DEVICE_ID_FALLBACK, false)
        val hasPairings = prefs.all.keys.any { it.startsWith(PAIRING_PREFIX) }
        if (existing != null && MAC_REGEX.matches(existing) && existing !in PLACEHOLDER_MACS) {
            // If an early-boot random fallback was stored before Bluetooth came up and no iPhone
            // has paired yet, transparently upgrade to the real hardware BT MAC once available.
            if (existingIsFallback && !hasPairings) {
                val hardware = readLocalBluetoothMac()
                if (hardware != null) {
                    prefs.edit()
                        .putString(KEY_DEVICE_ID, hardware)
                        .putBoolean(KEY_DEVICE_ID_FALLBACK, false)
                        .apply()
                    return hardware
                }
            }
            return existing
        }
        val hardware = readLocalBluetoothMac()
        val chosen = hardware ?: generateLocallyAdministeredMac()
        prefs.edit()
            .putString(KEY_DEVICE_ID, chosen)
            .putBoolean(KEY_DEVICE_ID_FALLBACK, hardware == null)
            .apply()
        return chosen
    }

    /**
     * Dynamically resolves the local hardware Bluetooth MAC on every wireless connect, iAP2
     * identification, and `/info` build (instead of latching an early-boot null/placeholder MAC
     * when `def_bluetooth_on=false`), falling back to [fallbackDeviceId] only while BT is unavailable.
     */
    fun resolveBluetoothMac(fallbackDeviceId: String = loadOrCreateDeviceId()): Pair<String, String> {
        val hardware = readLocalBluetoothMac()
        return if (hardware != null) {
            hardware to SOURCE_HARDWARE
        } else {
            fallbackDeviceId to SOURCE_DEVICE_ID_FALLBACK
        }
    }

    fun readLocalBluetoothMac(): String? {
        val fromSecure = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "bluetooth_address")
        }.getOrNull()?.trim()?.uppercase(Locale.ROOT)
        if (isUsableBluetoothMac(fromSecure)) {
            return fromSecure
        }
        @Suppress("MissingPermission", "HardwareIds")
        val fromAdapter = runCatching {
            val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter?.address
        }.getOrNull()?.trim()?.uppercase(Locale.ROOT)
        if (isUsableBluetoothMac(fromAdapter)) {
            return fromAdapter
        }
        return null
    }

    private fun isUsableBluetoothMac(mac: String?): Boolean {
        if (mac == null || !MAC_REGEX.matches(mac) || mac in PLACEHOLDER_MACS) return false
        return Mg4NetworkPolicy.parseUsableMacBytes(mac) != null
    }

    fun createPairingStore(): PairingStore {
        val store = PairingStore { identifier, longTermPublicKey ->
            runCatching {
                prefs.edit()
                    .putString(
                        PAIRING_PREFIX + identifier,
                        Base64.encodeToString(longTermPublicKey, Base64.NO_WRAP),
                    )
                    .apply()
            }.onFailure { err ->
                Log.w(TAG, "Failed to persist AirPlay pairing: ${err.message}")
            }
        }
        for ((key, value) in prefs.all) {
            if (!key.startsWith(PAIRING_PREFIX)) continue
            val id = key.removePrefix(PAIRING_PREFIX)
            val encoded = value as? String ?: continue
            val pub = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull() ?: continue
            if (pub.size == 32) store.load(id, pub)
        }
        return store
    }

    private fun generateLocallyAdministeredMac(): String {
        val bytes = ByteArray(6)
        SecureRandom().nextBytes(bytes)
        // Set locally-administered bit (0x02), clear multicast bit (0x01).
        bytes[0] = ((bytes[0].toInt() and 0xfe) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    companion object {
        private const val TAG = "MG4PlayIdentity"
        private const val PREFS_NAME = "mg4play_identity"
        private const val KEY_PRIV = "ed25519_priv"
        private const val KEY_PUB = "ed25519_pub"
        private const val KEY_PAIRING_ID = "pairing_id"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_ID_FALLBACK = "device_id_fallback"
        private const val PAIRING_PREFIX = "pair_"
        const val SOURCE_HARDWARE = "hardware"
        const val SOURCE_DEVICE_ID_FALLBACK = "deviceIdFallback"
        private val MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
        private val PLACEHOLDER_MACS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")
    }
}
