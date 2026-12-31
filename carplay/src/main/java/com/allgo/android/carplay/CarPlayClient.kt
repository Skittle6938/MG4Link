package com.allgo.android.carplay

import android.os.BadParcelableException
import android.os.Parcel
import android.os.Parcelable

/**
 * Exact Parcelable wire representation of AllGo's `com.allgo.android.carplay.CarPlayClient`,
 * verified byte-for-byte from `AllgoCarplay_EH32.vdex` (identical across all 26 MG4 firmwares).
 *
 * Wire order in `writeToParcel`:
 * 1. `long mNativeHandle`
 * 2. `int mStatus`
 * 3. `int mInfoMask`
 * 4. `long mClientID`
 * 5. `int mType` (`TRANSPORTMODE_USB = 1`, `TRANSPORTMODE_USBWIFI = 0`)
 * 6. `int (0|1)` + 6-byte `mBluetoothMac` (MUST be non-null 6 bytes for `com.allgo.rui`!)
 * 7. `int (0|1)` + 6-byte `mUsbMac`
 * 8. `int (0|1)` + 6-byte `mWifiMac`
 * 9. `String mName`
 * 10. `String mDevNode`
 */
class CarPlayClient(
    val mNativeHandle: Long = 0L,
    val mStatus: Int = STATUS_DISCONNECTED,
    val mInfoMask: Int = DEFAULT_INFO_MASK,
    val mClientID: Long = DEFAULT_CLIENT_ID,
    val mType: Int = TRANSPORTMODE_USB,
    bluetoothMac: ByteArray? = defaultBtMac(),
    usbMac: ByteArray? = null,
    wifiMac: ByteArray? = null,
    val mName: String = DEFAULT_NAME,
    val mDevNode: String? = null,
) : Parcelable {

    private val bluetoothMacBytes: ByteArray? = validateMacOrNull(bluetoothMac, "mBluetoothMac")
    private val usbMacBytes: ByteArray? = validateMacOrNull(usbMac, "mUsbMac")
    private val wifiMacBytes: ByteArray? = validateMacOrNull(wifiMac, "mWifiMac")

    val mBluetoothMac: ByteArray? get() = bluetoothMacBytes?.copyOf()
    val mUsbMac: ByteArray? get() = usbMacBytes?.copyOf()
    val mWifiMac: ByteArray? get() = wifiMacBytes?.copyOf()

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeLong(mNativeHandle)
        dest.writeInt(mStatus)
        dest.writeInt(mInfoMask)
        dest.writeLong(mClientID)
        dest.writeInt(mType)
        writeOptionalMac(dest, bluetoothMacBytes)
        writeOptionalMac(dest, usbMacBytes)
        writeOptionalMac(dest, wifiMacBytes)
        dest.writeString(mName)
        dest.writeString(mDevNode)
    }

    fun withStatus(newStatus: Int): CarPlayClient = CarPlayClient(
        mNativeHandle = mNativeHandle,
        mStatus = newStatus,
        mInfoMask = mInfoMask,
        mClientID = mClientID,
        mType = mType,
        bluetoothMac = bluetoothMacBytes,
        usbMac = usbMacBytes,
        wifiMac = wifiMacBytes,
        mName = mName,
        mDevNode = mDevNode,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CarPlayClient) return false
        return mNativeHandle == other.mNativeHandle &&
            mStatus == other.mStatus &&
            mInfoMask == other.mInfoMask &&
            mClientID == other.mClientID &&
            mType == other.mType &&
            bluetoothMacBytes.contentEquals(other.bluetoothMacBytes) &&
            usbMacBytes.contentEquals(other.usbMacBytes) &&
            wifiMacBytes.contentEquals(other.wifiMacBytes) &&
            mName == other.mName &&
            mDevNode == other.mDevNode
    }

    override fun hashCode(): Int {
        var result = mNativeHandle.hashCode()
        result = 31 * result + mStatus
        result = 31 * result + mInfoMask
        result = 31 * result + mClientID.hashCode()
        result = 31 * result + mType
        result = 31 * result + (bluetoothMacBytes?.contentHashCode() ?: 0)
        result = 31 * result + (usbMacBytes?.contentHashCode() ?: 0)
        result = 31 * result + (wifiMacBytes?.contentHashCode() ?: 0)
        result = 31 * result + mName.hashCode()
        result = 31 * result + (mDevNode?.hashCode() ?: 0)
        return result
    }

    companion object {
        const val MAC_LENGTH = 6
        const val DEFAULT_CLIENT_ID = 1L
        const val DEFAULT_INFO_MASK = 0x1F
        const val DEFAULT_NAME = "CarPlay"

        const val STATUS_DISCONNECTED = 0
        const val STATUS_CONNECTED = 1
        const val STATUS_SESSION_STARTED = 2

        const val TRANSPORTMODE_USBWIFI = 0
        const val TRANSPORTMODE_USB = 1

        private val DEFAULT_BT_MAC_BYTES: ByteArray = byteArrayOf(0x02, 0x4D, 0x47, 0x34, 0x43, 0x50)

        /**
         * Returns a fresh defensive copy of the locally-administered fallback MAC (`02:4D:47:34:43:50`)
         * used whenever the iPhone's Bluetooth MAC is not yet known — `com.allgo.rui` rejects
         * clients whose `mBluetoothMac` is null.
         */
        fun defaultBtMac(): ByteArray = DEFAULT_BT_MAC_BYTES.copyOf()

        /** Parses a colon-separated MAC string (`AA:BB:CC:DD:EE:FF`) into 6 bytes, or null if invalid. */
        fun parseMacString(mac: String?): ByteArray? {
            if (mac.isNullOrBlank()) return null
            val parts = mac.trim().split(':')
            if (parts.size != MAC_LENGTH) return null
            val out = ByteArray(MAC_LENGTH)
            for (i in 0 until MAC_LENGTH) {
                val value = parts[i].toIntOrNull(16) ?: return null
                if (value !in 0..0xFF) return null
                out[i] = value.toByte()
            }
            return out
        }

        private fun validateMacOrNull(mac: ByteArray?, field: String): ByteArray? {
            if (mac == null) return null
            require(mac.size == MAC_LENGTH) { "$field must be $MAC_LENGTH bytes (got ${mac.size})" }
            return mac.copyOf()
        }

        private fun writeOptionalMac(dest: Parcel, mac: ByteArray?) {
            if (mac != null) {
                dest.writeInt(1)
                dest.writeByteArray(mac)
            } else {
                dest.writeInt(0)
            }
        }

        private fun readOptionalMac(src: Parcel, field: String): ByteArray? {
            if (src.readInt() == 0) return null
            val buf = src.createByteArray()
                ?: throw BadParcelableException("$field presence flag was 1 but array was null")
            if (buf.size != MAC_LENGTH) {
                throw BadParcelableException("$field must be $MAC_LENGTH bytes (got ${buf.size})")
            }
            return buf
        }

        @JvmField
        val CREATOR: Parcelable.Creator<CarPlayClient> = object : Parcelable.Creator<CarPlayClient> {
            override fun createFromParcel(source: Parcel): CarPlayClient {
                val nativeHandle = source.readLong()
                val status = source.readInt()
                val infoMask = source.readInt()
                val clientId = source.readLong()
                val type = source.readInt()
                val btMac = readOptionalMac(source, "mBluetoothMac")
                val usbMac = readOptionalMac(source, "mUsbMac")
                val wifiMac = readOptionalMac(source, "mWifiMac")
                val name = source.readString().orEmpty()
                val devNode = source.readString()
                return CarPlayClient(
                    mNativeHandle = nativeHandle,
                    mStatus = status,
                    mInfoMask = infoMask,
                    mClientID = clientId,
                    mType = type,
                    bluetoothMac = btMac,
                    usbMac = usbMac,
                    wifiMac = wifiMac,
                    mName = name,
                    mDevNode = devNode,
                )
            }

            override fun newArray(size: Int): Array<CarPlayClient?> = arrayOfNulls(size)
        }
    }
}
