package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #86: the fields of the phone's navigation messages this app does not know, for the log. */
class NavFieldProbeTest {

    private fun varint(v: Long) = UnknownFieldSet.Field.newBuilder().addVarint(v).build()

    @Test fun `a message with known fields only has none`() {
        val position = NavigationStatus.NavigationCurrentPosition.newBuilder()
            .addDestinationDistances(NavigationStatus.NavigationDestinationDistance.newBuilder().setTimeToArrivalSeconds(600))
            .build()
        assertEquals(emptyList<String>(), NavFieldProbe.unknownFields(position))
    }

    @Test fun `an unknown number deep in a destination is found with its path`() {
        val distance = NavigationStatus.NavigationDestinationDistance.newBuilder().setTimeToArrivalSeconds(600)
            .setUnknownFields(UnknownFieldSet.newBuilder().addField(5, varint(42)).build())
        val position = NavigationStatus.NavigationCurrentPosition.newBuilder().addDestinationDistances(distance).build()
        assertEquals(listOf("destination_distances[0]#5 varint=42"), NavFieldProbe.unknownFields(position))
    }

    @Test fun `text gives its length only, a nested message its fields`() {
        val nested = UnknownFieldSet.newBuilder().addField(1, varint(87)).build()
        val unknown = UnknownFieldSet.newBuilder()
            .addField(6, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("10 Downing Street")).build())
            .addField(7, UnknownFieldSet.Field.newBuilder().addLengthDelimited(nested.toByteString()).build())
            .build()
        val fields = NavFieldProbe.unknownFields(NavigationStatus.NavigationCurrentPosition.newBuilder().setUnknownFields(unknown).build())
        assertEquals(listOf("#6 bytes(17)", "#7#1 varint=87"), fields)
        assertTrue(fields.none { it.contains("Downing") })
    }

    @Test fun `a float is shown both ways`() {
        val bits = java.lang.Float.floatToIntBits(0.42f)
        val unknown = UnknownFieldSet.newBuilder().addField(9, UnknownFieldSet.Field.newBuilder().addFixed32(bits).build()).build()
        val line = NavFieldProbe.unknownFields(NavigationStatus.NavigationCurrentPosition.newBuilder().setUnknownFields(unknown).build()).single()
        assertTrue(line, line.startsWith("#9 fixed32=") && line.contains("float 0.42"))
    }
}
