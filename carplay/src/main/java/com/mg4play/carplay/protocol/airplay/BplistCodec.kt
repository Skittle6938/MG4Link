/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.airplay

/**
 * Minimal Apple binary property list (bplist00) codec for the CarPlay control channel.
 *
 * It covers the subset the stack emits and reads: dictionaries, arrays, ASCII and UTF-16
 * strings, raw data, signed and unsigned integers (including 16-byte 0x14 uint64 values),
 * 32/64-bit reals, and booleans. Dictionary keys are serialized in insertion order, matching
 * the reference implementation this stack targets.
 */
object BplistCodec {
    private val magic = "bplist00".toByteArray(Charsets.US_ASCII)

    fun decode(bytes: ByteArray): Any? {
        require(bytes.size >= 40) { "bplist: too short" }
        require(bytes.copyOfRange(0, magic.size).contentEquals(magic)) { "bplist: bad magic" }

        val trailer = bytes.size - 32
        val offsetSize = bytes[trailer + 6].toInt() and 0xff
        val refSize = bytes[trailer + 7].toInt() and 0xff
        require(offsetSize == 1 || offsetSize == 2 || offsetSize == 4 || offsetSize == 8) {
            "bplist: invalid offsetSize $offsetSize"
        }
        require(refSize == 1 || refSize == 2 || refSize == 4 || refSize == 8) {
            "bplist: invalid refSize $refSize"
        }
        val numObjectsLong = readBigEndianLong(bytes, (trailer + 8).toLong(), 8)
        require(numObjectsLong in 1L..MAX_OBJECTS.toLong()) {
            "bplist: invalid object count $numObjectsLong"
        }
        val numObjects = numObjectsLong.toInt()
        val topObjectLong = readBigEndianLong(bytes, (trailer + 16).toLong(), 8)
        require(topObjectLong in 0L until numObjectsLong) {
            "bplist: invalid topObject $topObjectLong"
        }
        val topObject = topObjectLong.toInt()
        val offsetTable = readBigEndianLong(bytes, (trailer + 24).toLong(), 8)
        require(offsetTable in magic.size.toLong()..trailer.toLong()) {
            "bplist: invalid offset table $offsetTable"
        }
        val tableBytes = numObjectsLong * offsetSize.toLong()
        require(tableBytes <= trailer.toLong() - offsetTable) {
            "bplist: offset table exceeds trailer"
        }

        val offsets = LongArray(numObjects)
        for (index in offsets.indices) {
            val offset = readBigEndianLong(bytes, offsetTable + index.toLong() * offsetSize, offsetSize)
            require(offset in magic.size.toLong() until offsetTable) {
                "bplist: object $index offset out of bounds ($offset)"
            }
            offsets[index] = offset
        }
        return readObject(
            bytes = bytes,
            offsets = offsets,
            dataEnd = offsetTable.toInt(),
            refSize = refSize,
            index = topObject,
            depth = 0,
            visiting = BooleanArray(numObjects),
        )
    }

    fun encode(root: Any?): ByteArray {
        val nodes = ArrayList<Node>()

        fun add(value: Any?): Int {
            val index = nodes.size
            nodes.add(Leaf(ByteArray(0)))
            when (value) {
                is Boolean -> nodes[index] = Leaf(byteArrayOf(if (value) 0x09 else 0x08))
                is java.math.BigInteger -> {
                    require(value.signum() >= 0) { "bplist: negative integers are not supported" }
                    require(value.bitLength() <= 64) { "bplist: integer exceeds 64 bits" }
                    nodes[index] = Leaf(encodeUnsignedInt(value))
                }
                is Byte, is Short, is Int, is Long -> {
                    val number = (value as Number).toLong()
                    nodes[index] = if (number >= 0) {
                        Leaf(encodeInt(number))
                    } else {
                        Leaf(byteArrayOf(0x13) + bigEndian(number, 8))
                    }
                }
                is Float, is Double -> {
                    val number = (value as Number).toDouble()
                    nodes[index] = Leaf(byteArrayOf(0x23) + bigEndian(number.toRawBits(), 8))
                }
                is String -> nodes[index] = Leaf(encodeString(value))
                is ByteArray -> nodes[index] = Leaf(marker(0x4, value.size) + value)
                is List<*> -> {
                    val refs = value.map { add(it) }.toIntArray()
                    nodes[index] = Container(marker(0xa, value.size), refs)
                }
                is Map<*, *> -> {
                    val entries = value.entries.toList()
                    val keyRefs = entries.map { add(it.key.toString()) }.toIntArray()
                    val valueRefs = entries.map { add(it.value) }.toIntArray()
                    nodes[index] = Container(marker(0xd, entries.size), keyRefs + valueRefs)
                }
                else -> throw IllegalArgumentException("bplist: unsupported value $value")
            }
            return index
        }

        val topIndex = add(root)
        val refSize = when {
            nodes.size > 0xffff -> 4
            nodes.size > 0xff -> 2
            else -> 1
        }

        val parts = ArrayList<ByteArray>(nodes.size + 2)
        parts.add(magic)
        var cursor = magic.size
        val offsets = ArrayList<Int>(nodes.size)
        for (node in nodes) {
            offsets.add(cursor)
            val serialized = when (node) {
                is Leaf -> node.body
                is Container -> node.head + refBytes(node.refs, refSize)
            }
            parts.add(serialized)
            cursor += serialized.size
        }

        val offsetTableOffset = cursor
        val offsetSize = when {
            cursor > 0xffff -> 4
            cursor > 0xff -> 2
            else -> 1
        }
        for (offset in offsets) parts.add(bigEndian(offset.toLong(), offsetSize))

        val trailer = ByteArray(32)
        trailer[6] = offsetSize.toByte()
        trailer[7] = refSize.toByte()
        writeBigEndian(trailer, 8, nodes.size.toLong(), 8)
        writeBigEndian(trailer, 16, topIndex.toLong(), 8)
        writeBigEndian(trailer, 24, offsetTableOffset.toLong(), 8)
        parts.add(trailer)
        return concatBytes(*parts.toTypedArray())
    }

    private fun readObject(
        bytes: ByteArray,
        offsets: LongArray,
        dataEnd: Int,
        refSize: Int,
        index: Int,
        depth: Int,
        visiting: BooleanArray,
    ): Any? {
        require(depth <= MAX_DEPTH) { "bplist: maximum nesting depth exceeded" }
        require(index in offsets.indices) { "bplist: object index out of range ($index)" }
        require(!visiting[index]) { "bplist: cyclic object reference ($index)" }
        visiting[index] = true
        try {
            var position = offsets[index].toInt()
            require(position in magic.size until dataEnd) { "bplist: object position out of bounds" }
            val markerByte = bytes[position].toInt() and 0xff
            val type = markerByte ushr 4
            val nibble = markerByte and 0x0f
            position++

            fun requireAvailable(needed: Int) {
                require(needed >= 0 && needed <= dataEnd - position) {
                    "bplist: truncated object (need=$needed, avail=${dataEnd - position})"
                }
            }

            fun readCount(): Int {
                if (nibble != 0x0f) return nibble
                requireAvailable(1)
                val sizeMarker = bytes[position].toInt() and 0xff
                position++
                val log = sizeMarker and 0x0f
                require(log in 0..3) { "bplist: invalid count size log $log" }
                val intBytes = 1 shl log
                requireAvailable(intBytes)
                val countLong = readBigEndianLong(bytes, position.toLong(), intBytes)
                require(countLong in 0L..MAX_CONTAINER_ELEMENTS.toLong()) {
                    "bplist: invalid length $countLong"
                }
                position += intBytes
                return countLong.toInt()
            }

            return when (type) {
                0x0 -> when (nibble) {
                    0x00 -> null
                    0x08 -> false
                    0x09 -> true
                    else -> throw IllegalArgumentException("bplist: unsupported primitive 0x0$nibble")
                }
                0x1 -> {
                    require(nibble in 0..4) { "bplist: invalid int size log $nibble" }
                    val size = 1 shl nibble
                    requireAvailable(size)
                    if (size == 16) {
                        java.math.BigInteger(bytes.copyOfRange(position, position + size))
                    } else {
                        readBigEndianLong(bytes, position.toLong(), size)
                    }
                }
                0x2 -> {
                    require(nibble in 2..3) { "bplist: invalid real size log $nibble" }
                    val size = 1 shl nibble
                    requireAvailable(size)
                    when (size) {
                        4 -> Float.fromBits(readBigEndianLong(bytes, position.toLong(), size).toInt())
                        8 -> Double.fromBits(readBigEndianLong(bytes, position.toLong(), size))
                        else -> throw IllegalArgumentException("bplist: unsupported real size $size")
                    }
                }
                // Date: 8-byte real, seconds since 2001-01-01 UTC.
                0x3 -> {
                    requireAvailable(8)
                    java.util.Date(
                        Math.round((Double.fromBits(readBigEndianLong(bytes, position.toLong(), 8)) + APPLE_EPOCH_SECONDS) * 1000),
                    )
                }
                0x4 -> {
                    val count = readCount()
                    requireAvailable(count)
                    bytes.copyOfRange(position, position + count)
                }
                // UID (keyed archives): its integer value.
                0x8 -> {
                    val size = nibble + 1
                    require(size in 1..8) { "bplist: invalid UID size $size" }
                    requireAvailable(size)
                    readBigEndianLong(bytes, position.toLong(), size)
                }
                0x5 -> {
                    val count = readCount()
                    requireAvailable(count)
                    String(bytes, position, count, Charsets.US_ASCII)
                }
                0x6 -> {
                    val count = readCount()
                    require(count <= (dataEnd - position) / 2) { "bplist: truncated UTF-16 string" }
                    String(bytes, position, count * 2, Charsets.UTF_16BE)
                }
                0xa, 0xc -> {
                    val count = readCount()
                    require(count <= (dataEnd - position) / refSize) { "bplist: truncated array refs" }
                    val array = ArrayList<Any?>(count)
                    for (i in 0 until count) {
                        val reference = readBigEndianLong(bytes, position + i.toLong() * refSize, refSize).toInt()
                        array.add(readObject(bytes, offsets, dataEnd, refSize, reference, depth + 1, visiting))
                    }
                    array
                }
                0xd -> {
                    val count = readCount()
                    require(count <= (dataEnd - position) / (2 * refSize)) { "bplist: truncated dict refs" }
                    val dict = LinkedHashMap<String, Any?>(count)
                    for (i in 0 until count) {
                        val keyReference = readBigEndianLong(bytes, position + i.toLong() * refSize, refSize).toInt()
                        val valueReference =
                            readBigEndianLong(bytes, position + (count + i).toLong() * refSize, refSize).toInt()
                        dict[readObject(bytes, offsets, dataEnd, refSize, keyReference, depth + 1, visiting).toString()] =
                            readObject(bytes, offsets, dataEnd, refSize, valueReference, depth + 1, visiting)
                    }
                    dict
                }
                else -> throw IllegalArgumentException("bplist: unsupported object type 0x${type.toString(16)}")
            }
        } finally {
            visiting[index] = false
        }
    }

    private fun encodeString(value: String): ByteArray {
        val ascii = value.all { it.code <= 0x7f }
        return if (ascii) {
            marker(0x5, value.length) + value.toByteArray(Charsets.US_ASCII)
        } else {
            marker(0x6, value.length) + value.toByteArray(Charsets.UTF_16BE)
        }
    }

    private fun encodeInt(number: Long): ByteArray {
        val size = when {
            number > 0xffffffffL -> 8
            number > 0xffffL -> 4
            number > 0xffL -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf((0x10 or log).toByte()) + bigEndian(number, size)
    }

    private fun encodeUnsignedInt(number: java.math.BigInteger): ByteArray {
        val size = when {
            number.bitLength() > 32 -> 8
            number.bitLength() > 16 -> 4
            number.bitLength() > 8 -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        val raw = number.toByteArray()
        val out = ByteArray(size)
        val copyLen = minOf(raw.size, size)
        raw.copyInto(
            destination = out,
            destinationOffset = size - copyLen,
            startIndex = raw.size - copyLen,
            endIndex = raw.size,
        )
        return byteArrayOf((0x10 or log).toByte()) + out
    }

    private fun marker(type: Int, count: Int): ByteArray {
        if (count < 0x0f) return byteArrayOf(((type shl 4) or count).toByte())
        val size = when {
            count > 0xffff -> 4
            count > 0xff -> 2
            else -> 1
        }
        val log = when (size) {
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf(((type shl 4) or 0x0f).toByte(), (0x10 or log).toByte()) +
            bigEndian(count.toLong(), size)
    }

    private fun refBytes(refs: IntArray, refSize: Int): ByteArray {
        val output = ByteArray(refs.size * refSize)
        for (index in refs.indices) writeBigEndian(output, index * refSize, refs[index].toLong(), refSize)
        return output
    }

    private fun bigEndian(value: Long, size: Int): ByteArray {
        val output = ByteArray(size)
        writeBigEndian(output, 0, value, size)
        return output
    }

    private fun writeBigEndian(target: ByteArray, offset: Int, value: Long, size: Int) {
        var current = value
        for (index in size - 1 downTo 0) {
            target[offset + index] = (current and 0xff).toByte()
            current = current ushr 8
        }
    }

    private fun readBigEndianLong(bytes: ByteArray, offset: Long, size: Int): Long {
        var value = 0L
        var base = offset.toInt()
        for (index in 0 until size) {
            value = (value shl 8) or (bytes[base + index].toLong() and 0xffL)
        }
        return value
    }

    private sealed class Node
    private class Leaf(val body: ByteArray) : Node()
    private class Container(val head: ByteArray, val refs: IntArray) : Node()

    private const val APPLE_EPOCH_SECONDS = 978_307_200.0
    private const val MAX_OBJECTS = 16_384
    private const val MAX_DEPTH = 32
    private const val MAX_CONTAINER_ELEMENTS = 1_048_576
}
