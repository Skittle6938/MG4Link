package com.mg4play.carplay.mfi

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Deterministic non-zero `CPStatus` returned by `/system/bin/mfid` (do not reconnect/retry). */
class MfiStatusException(
    val callName: String,
    val status: Int,
) : IOException("$callName failed with CPStatus=$status")

/**
 * Pure Kotlin wire codec & RPC client for MG4's `/system/bin/mfid` daemon over `/dev/socket/MFISocket`.
 *
 * Wire protocol verified against `/system/bin/mfid` and `/system/lib64/libmfi_cp.so` across all
 * 26 MG4 firmwares and live-tested on MG4 hardware (`0x00000300` MFi 3.0 EC P-256):
 * - Transport: `AF_UNIX SOCK_STREAM` at `/dev/socket/MFISocket` (`0660 root:system`)
 * - Framing: `[4-byte little-endian uint32 payloadLen][payloadLen bytes RPCProtoMessage]`
 * - Protobuf (proto2):
 *   - `ArgMessage { required int32 datatype = 1; required bytes argument = 2; }`
 *   - `RPCProtoMessage { required int32 tx_id = 1; required int32 opcode = 2; repeated ArgMessage arg = 3; }`
 * - Datatypes: `4 = uint32 (4B LE)`, `5 = int32 (4B LE)`, `8 = generic bytes`
 * - Opcodes: `0 = GetDeviceId`, `1 = GetCertificate`, `2 = CreateSignature`, `3 = ReadCertificateSerialNum`
 */
internal object MfiSocketCodec {

    const val SOCKET_PATH = "/dev/socket/MFISocket"

    const val OPCODE_GET_DEVICE_ID = 0
    const val OPCODE_GET_CERTIFICATE = 1
    const val OPCODE_CREATE_SIGNATURE = 2
    const val OPCODE_READ_CERT_SERIAL = 3

    const val TYPE_UINT32 = 4
    const val TYPE_INT32 = 5
    const val TYPE_GENERIC = 8

    const val MAX_FRAME_BYTES = 64 * 1024

    data class Arg(val dataType: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Arg && dataType == other.dataType && data.contentEquals(other.data))

        override fun hashCode(): Int = 31 * dataType + data.contentHashCode()
    }

    data class RpcMessage(val txId: Int, val opcode: Int, val args: List<Arg>)

    fun encodeFrame(msg: RpcMessage): ByteArray {
        val payload = encodeRpcMessage(msg)
        val frame = ByteArray(4 + payload.size)
        ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size)
        System.arraycopy(payload, 0, frame, 4, payload.size)
        return frame
    }

    @Throws(IOException::class)
    fun readFrame(input: InputStream): RpcMessage {
        val lenBuf = readFully(input, 4)
        val payloadLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
        if (payloadLen <= 0 || payloadLen > MAX_FRAME_BYTES) {
            throw IOException("Invalid MFISocket payload length: $payloadLen")
        }
        val payload = readFully(input, payloadLen)
        return decodeRpcMessage(payload)
    }

    fun encodeRpcMessage(msg: RpcMessage): ByteArray {
        val bos = ByteArrayOutputStream()
        writeVarintField(bos, 1, msg.txId)
        writeVarintField(bos, 2, msg.opcode)
        for (arg in msg.args) {
            writeBytesField(bos, 3, encodeArg(arg))
        }
        return bos.toByteArray()
    }

    @Throws(IOException::class)
    fun decodeRpcMessage(data: ByteArray): RpcMessage {
        var txId = 0
        var opcode = -1
        val args = ArrayList<Arg>()
        val pos = intArrayOf(0)
        while (pos[0] < data.size) {
            val tag = readVarint(data, pos)
            val field = tag ushr 3
            val wireType = (tag and 0x07L).toInt()
            if (field <= 0L) throw IOException("Illegal protobuf field number: $field")
            when {
                field == 1L && wireType == 0 -> txId = readVarint(data, pos).toInt()
                field == 2L && wireType == 0 -> opcode = readVarint(data, pos).toInt()
                field == 3L && wireType == 2 -> args.add(decodeArg(readLengthDelimited(data, pos)))
                else -> skipField(data, pos, wireType)
            }
        }
        return RpcMessage(txId, opcode, args)
    }

    fun writeUint32Le(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    @Throws(IOException::class)
    fun readUint32Le(data: ByteArray): Long {
        if (data.size != 4) throw IOException("Expected 4 bytes for uint32, got ${data.size}")
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    @Throws(IOException::class)
    fun readInt32Le(data: ByteArray): Int {
        if (data.size != 4) throw IOException("Expected 4 bytes for int32, got ${data.size}")
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int
    }

    @Throws(IOException::class)
    fun exchange(
        input: InputStream,
        output: OutputStream,
        txId: Int,
        opcode: Int,
        args: List<Arg>,
        callName: String,
    ): ByteArray {
        val frame = encodeFrame(RpcMessage(txId, opcode, args))
        output.write(frame)
        output.flush()
        val reply = readFrame(input)
        if (reply.txId != txId) {
            throw IOException("$callName: MFISocket tx_id mismatch (sent=$txId got=${reply.txId})")
        }
        if (reply.opcode != opcode) {
            throw IOException("$callName: MFISocket opcode mismatch (sent=$opcode got=${reply.opcode})")
        }
        if (reply.args.size < 2) {
            throw IOException("$callName: expected 2 args (value + status), got ${reply.args.size}")
        }
        val status = readInt32Le(reply.args[1].data)
        if (status != 0) {
            throw MfiStatusException(callName, status)
        }
        return reply.args[0].data
    }

    private fun encodeArg(arg: Arg): ByteArray {
        val bos = ByteArrayOutputStream()
        writeVarintField(bos, 1, arg.dataType)
        writeBytesField(bos, 2, arg.data)
        return bos.toByteArray()
    }

    @Throws(IOException::class)
    private fun decodeArg(data: ByteArray): Arg {
        var dataType = -1
        var argument = ByteArray(0)
        val pos = intArrayOf(0)
        while (pos[0] < data.size) {
            val tag = readVarint(data, pos)
            val field = tag ushr 3
            val wireType = (tag and 0x07L).toInt()
            if (field <= 0L) throw IOException("Illegal protobuf field number in ArgMessage: $field")
            when {
                field == 1L && wireType == 0 -> dataType = readVarint(data, pos).toInt()
                field == 2L && wireType == 2 -> argument = readLengthDelimited(data, pos)
                else -> skipField(data, pos, wireType)
            }
        }
        return Arg(dataType, argument)
    }

    @Throws(IOException::class)
    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n < 0) {
                throw EOFException("Unexpected EOF from MFISocket after $offset/$length bytes")
            }
            offset += n
        }
        return buf
    }

    private fun writeVarintField(bos: ByteArrayOutputStream, field: Int, value: Int) {
        writeVarint(bos, (field.toLong() shl 3) or 0L)
        writeVarint(bos, value.toLong())
    }

    private fun writeBytesField(bos: ByteArrayOutputStream, field: Int, value: ByteArray) {
        writeVarint(bos, (field.toLong() shl 3) or 2L)
        writeVarint(bos, value.size.toLong() and 0xFFFFFFFFL)
        bos.write(value, 0, value.size)
    }

    private fun writeVarint(bos: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            bos.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        bos.write(v.toInt())
    }

    @Throws(IOException::class)
    private fun readVarint(data: ByteArray, pos: IntArray): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos[0] >= data.size) throw EOFException("Truncated protobuf varint")
            val b = data[pos[0]++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IOException("Malformed protobuf varint")
    }

    @Throws(IOException::class)
    private fun readLengthDelimited(data: ByteArray, pos: IntArray): ByteArray {
        val lenLong = readVarint(data, pos)
        if (lenLong < 0L || lenLong > data.size - pos[0]) {
            throw IOException("Truncated protobuf length-delimited field: $lenLong")
        }
        val len = lenLong.toInt()
        val out = data.copyOfRange(pos[0], pos[0] + len)
        pos[0] += len
        return out
    }

    @Throws(IOException::class)
    private fun skipField(data: ByteArray, pos: IntArray, wireType: Int) {
        when (wireType) {
            0 -> readVarint(data, pos)
            1 -> pos[0] += 8
            2 -> readLengthDelimited(data, pos)
            5 -> pos[0] += 4
            else -> throw IOException("Unsupported protobuf wire type: $wireType")
        }
        if (pos[0] > data.size) throw EOFException("Skipped past end of protobuf buffer")
    }
}
