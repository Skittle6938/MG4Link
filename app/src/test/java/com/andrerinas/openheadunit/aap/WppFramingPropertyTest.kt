package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.bytes
import com.andrerinas.openheadunit.testing.intIn
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The wireless handshake's framing, which no log shows when it is wrong: the phone silently drops a
 * header it cannot read. Every length and type the fields hold reads back; nothing wraps.
 */
class WppFramingPropertyTest {

    @Test fun `every size and type the fields hold read back from the 4 header bytes`() {
        forAll({ it.intIn(0..0xFFFF) to it.intIn(0..0xFFFF) }, cases = 20_000) { (size, type) ->
            val header = WppFraming.encodeHeader(size, type)
            assertEquals(WppFraming.HEADER_SIZE, header.size)
            assertEquals(size, WppFraming.decodePayloadSize(header))
            assertEquals(type, WppFraming.decodeType(header))
        }
    }

    @Test fun `a size or a type that does not fit is refused, never wrapped`() {
        val gen = { r: java.util.Random ->
            val outside = if (r.nextBoolean()) r.intIn(0x10000..Int.MAX_VALUE) else r.intIn(Int.MIN_VALUE..-1)
            if (r.nextBoolean()) outside to r.intIn(0..0xFFFF) else r.intIn(0..0xFFFF) to outside
        }
        forAll(gen) { (size, type) ->
            assertThrows(IllegalArgumentException::class.java) { WppFraming.encodeHeader(size, type) }
        }
    }

    @Test fun `a frame is its header then the payload, and what follows the header does not change it`() {
        forAll({ it.bytes(3_000) to it.intIn(0..0xFFFF) }, cases = 500) { (payload, type) ->
            val frame = WppFraming.encodeFrame(payload, type)
            assertArrayEquals(payload, frame.copyOfRange(WppFraming.HEADER_SIZE, frame.size))
            assertEquals(payload.size, WppFraming.decodePayloadSize(frame))
            assertEquals(type, WppFraming.decodeType(frame))
        }
    }
}
