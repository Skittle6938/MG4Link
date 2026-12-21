package com.andrerinas.openheadunit.aap.protocol.messages

import com.andrerinas.openheadunit.aap.Utils

object Messages {
    const val DEF_BUFFER_LENGTH = 131080

    val versionRequest: ByteArray
        get() = versionRequest(DEFAULT_VERSION)

    /**
     * The protocol version asked of the phone, as "major.minor". Above 5.0 Maps sends its battery
     * forecast (0x8008), which the arrival figure, the preheat and the trip recorder use.
     */
    const val DEFAULT_VERSION = "7.0"

    /** Name of the Settings.Global key that overrides [DEFAULT_VERSION], for tests on the car. */
    const val TEST_VERSION_KEY = "mg4link_test_protocol_version"

    /** The version asked when a phone refused [DEFAULT_VERSION]: the one MG4Link asked before. */
    const val LEGACY_VERSION = "1.7"

    /**
     * Set when a phone refused the default version in this run of the app: the following
     * connections ask for [LEGACY_VERSION]. It clears at the next start of the app.
     */
    @Volatile var legacyFallback = false

    /** The version to ask for: the adb test override first, then the default unless a phone refused it. */
    fun versionToAsk(testOverride: String?): String =
        parseVersion(testOverride)?.let { "${it.first}.${it.second}" }
            ?: if (legacyFallback) LEGACY_VERSION else DEFAULT_VERSION

    /**
     * The status of a version response read into [buffer] ([length] bytes, header included):
     * 0 when the phone accepts the version, another value when it refuses it, null when too short.
     */
    fun versionResponseStatus(buffer: ByteArray, length: Int): Int? =
        if (length < 12) null else ((buffer[10].toInt() and 0xFF) shl 8) or (buffer[11].toInt() and 0xFF)

    /**
     * True when the next connections should ask for [LEGACY_VERSION]: a version above it was asked
     * and the phone refused it, or answered in plaintext without ever sending a version response.
     * Encrypted frames / stale data from a previous session ([staleSessionData]) do not indicate a
     * protocol version refusal and must not trigger the fallback.
     */
    fun shouldFallBack(
        asked: String,
        status: Int?,
        received: Boolean,
        peerSentBytes: Boolean,
        staleSessionData: Boolean = false
    ): Boolean {
        val (major, minor) = parseVersion(asked) ?: return false
        val (legacyMajor, legacyMinor) = parseVersion(LEGACY_VERSION)!!
        if (major < legacyMajor || (major == legacyMajor && minor <= legacyMinor)) return false
        return if (received) status != null && status != 0 else peerSentBytes && !staleSessionData
    }

    /** The version asked of the phone in the current (or last) session, major to minor. */
    @Volatile var askedVersion: Pair<Int, Int> = 7 to 0

    /** True when the asked version is at least [major].[minor]. */
    fun askedAtLeast(major: Int, minor: Int): Boolean =
        askedVersion.first > major || (askedVersion.first == major && askedVersion.second >= minor)

    /** "7.0" gives 7 and 0; anything else than two numbers from 0 to 255 gives null. */
    fun parseVersion(text: String?): Pair<Int, Int>? {
        val parts = text?.trim()?.split('.') ?: return null
        if (parts.size != 2) return null
        val major = parts[0].toIntOrNull() ?: return null
        val minor = parts[1].toIntOrNull() ?: return null
        return if (major in 1..255 && minor in 0..255) major to minor else null
    }

    /** The version request for [version]; one that cannot be read falls back to [DEFAULT_VERSION]. */
    fun versionRequest(version: String?): ByteArray {
        val (major, minor) = parseVersion(version) ?: parseVersion(DEFAULT_VERSION)!!
        val data = byteArrayOf(0, major.toByte(), 0, minor.toByte())
        return createRawMessage(0, 3, 1, data, data.size)
    }

    // byte ac_buf [] = {0, 3, 0, 4, 0, 4, 8, 0};
    val statusOk: ByteArray
        get() = createRawMessage(0, 3, 4, byteArrayOf(8, 0), 2)

    fun createRawMessage(chan: Int, flags: Int, type: Int, data: ByteArray): ByteArray =
            createRawMessage(chan, flags, type, data, data.size)

    // 1.7 by default, as current head units announce: at 1.2 the phone only sends the old
    // next-turn events, never the route state with its stops and times (needed for battery preheating).

    private fun createRawMessage(chan: Int, flags: Int, type: Int, data: ByteArray, size: Int): ByteArray {

        val total = 6 + size
        val buffer = ByteArray(total)

        buffer[0] = chan.toByte()
        buffer[1] = flags.toByte()
        Utils.intToBytes(size + 2, 2, buffer)
        Utils.intToBytes(type, 4, buffer)

        System.arraycopy(data, 0, buffer, 6, size)
        return buffer
    }
}
