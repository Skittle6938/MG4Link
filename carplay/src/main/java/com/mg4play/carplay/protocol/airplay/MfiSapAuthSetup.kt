/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) to authenticate strictly via MG4's native MFi hardware socket.
 */
package com.mg4play.carplay.protocol.airplay

import com.mg4play.carplay.mfi.MfiAuthenticator
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * CarPlay `/auth-setup` MFi-SAP responder (accessory side).
 *
 * Proves MFi hardware licensing to the iPhone. Request layout:
 * `[1-byte version=1][32-byte controller X25519 public key]`.
 * Response layout:
 * `[32-byte accessory X25519 pubkey][u32be certLen][DER cert][u32be sigLen][AES-128-CTR(sig)]`.
 *
 * MG4's MFi 3.0 coprocessor (`protocolMajor() == 3`) signs the 32-byte SHA-256 digest of
 * `accessoryPub || peerPub` and returns a 64-byte raw ECDSA P-256 signature.
 */
object MfiSapAuthSetup {
    private const val VERSION = 0x01
    private const val PUBLIC_KEY_BYTES = 32

    /** Returns the raw binary response, or null when the request or shared secret is invalid. */
    fun handle(body: ByteArray, mfi: MfiAuthenticator): ByteArray? {
        if (body.size != 1 + PUBLIC_KEY_BYTES || (body[0].toInt() and 0xff) != VERSION) return null
        val peerPublicKey = body.copyOfRange(1, body.size)

        val pair = AirPlayCrypto.x25519Generate()
        val shared = try {
            AirPlayCrypto.x25519Shared(pair.privateKey, peerPublicKey)
        } catch (_: Exception) {
            return null
        }
        if (shared.all { it.toInt() == 0 }) return null

        val aesKey = sha1("AES-KEY".asciiBytes(), shared).copyOf(16)
        val aesIv = sha1("AES-IV".asciiBytes(), shared).copyOf(16)

        val certificate = try {
            mfi.readCertificate()
        } catch (error: IOException) {
            throw IOException("MFi readCertificate failed during /auth-setup: ${error.message}", error)
        }
        val digest = if (mfi.protocolMajor() == 2) {
            sha1(pair.publicKey, peerPublicKey)
        } else {
            sha256(pair.publicKey, peerPublicKey)
        }
        val signature = try {
            mfi.signChallenge(digest)
        } catch (error: IOException) {
            throw IOException("MFi signChallenge failed during /auth-setup: ${error.message}", error)
        }
        val encryptedSignature = aesCtr128(
            aesKey,
            aesIv,
            signature,
        )
        return buildMfiResponse(pair.publicKey, certificate, encryptedSignature)
    }

    private fun buildMfiResponse(
        publicKey: ByteArray,
        certificate: ByteArray,
        encryptedSignature: ByteArray,
    ): ByteArray {
        val response = ByteArray(32 + 4 + certificate.size + 4 + encryptedSignature.size)
        publicKey.copyInto(response, 0)
        putU32(response, 32, certificate.size)
        certificate.copyInto(response, 36)
        putU32(response, 36 + certificate.size, encryptedSignature.size)
        encryptedSignature.copyInto(response, 40 + certificate.size)
        return response
    }

    private fun sha1(vararg parts: ByteArray): ByteArray = digest("SHA-1", parts)

    private fun sha256(vararg parts: ByteArray): ByteArray = digest("SHA-256", parts)

    private fun digest(algorithm: String, parts: Array<out ByteArray>): ByteArray {
        val md = MessageDigest.getInstance(algorithm)
        for (part in parts) md.update(part)
        return md.digest()
    }

    private fun aesCtr128(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
