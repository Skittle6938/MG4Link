package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.Channel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavFragmentsTest {
    private val first = 0x09
    private val middle = 0x08
    private val last = 0x0A
    private val whole = 0x0B

    @Test fun `a message cut in three is put back whole, with its first fragment's type`() {
        val f = NavFragments()
        assertTrue(f.isFragment(first)); assertTrue(f.isFragment(middle)); assertTrue(f.isFragment(last))
        assertFalse(f.isFragment(whole)); assertFalse(f.isFragment(0x0F))
        // First fragment: 2 type bytes then payload; the others: payload from the start.
        assertNull(f.onFragment(first, 0x8009, byteArrayOf(0x80.toByte(), 0x09, 1, 2), 2, 4))
        // A continuation whose bytes read 00 07 (a channel open) is only payload here.
        assertNull(f.onFragment(middle, 0x0007, byteArrayOf(0, 7, 3), 0, 3))
        val done = f.onFragment(last, 0x1234, byteArrayOf(4, 5), 0, 2)!!
        assertEquals(0x8009, done.first)
        assertArrayEquals(byteArrayOf(1, 2, 0, 7, 3, 4, 5), done.second)
    }

    @Test fun `pieces whose start was never seen are dropped, and a new first starts over`() {
        val f = NavFragments()
        assertNull(f.onFragment(middle, 7, byteArrayOf(0, 7), 0, 2))
        assertNull(f.onFragment(last, 7, byteArrayOf(0, 7), 0, 2))
        assertNull(f.onFragment(first, 0x8008, byteArrayOf(0x80.toByte(), 8, 9), 2, 3))
        assertNull(f.onFragment(first, 0x8009, byteArrayOf(0x80.toByte(), 9, 1), 2, 3))
        assertEquals(0x8009 to listOf<Byte>(1, 2), f.onFragment(last, 0, byteArrayOf(2), 0, 1)!!.let { it.first to it.second.toList() })
    }

    @Test fun `a message larger than the cap is dropped whole, and the next one still comes through`() {
        val f = NavFragments(cap = 4)
        assertNull(f.onFragment(first, 0x8009, byteArrayOf(0, 0, 1, 2, 3), 2, 5))
        assertNull(f.onFragment(last, 0, byteArrayOf(4, 5), 0, 2))
        assertNull(f.onFragment(first, 0x8008, byteArrayOf(0, 0, 1), 2, 3))
        assertEquals(0x8008, f.onFragment(last, 0, byteArrayOf(2), 0, 1)!!.first)
    }

    @Test fun `the rebuilt message parses like one that came whole, and the log shows its payload only`() {
        val m = AapNavigation.whole(0x8008, byteArrayOf(0x0a, 0x02, 0x08, 0x05))
        assertEquals(Channel.ID_NAV, m.channel)
        assertEquals(0x8008, m.type)
        val parsed = m.parse(com.google.protobuf.Empty.newBuilder()).buildPartial()
        assertTrue(parsed.unknownFields.hasField(1))
        assertEquals("size 4: 0a020805", AapNavigation.hexPreview(m))
        // A short message whose size counts the two type bytes: no byte past the payload.
        val short = AapMessage(Channel.ID_NAV, 0x0B.toByte(), 0x8008, 2, 3, byteArrayOf(0x80.toByte(), 8, 0x2a))
        assertEquals("size 1: 2a", AapNavigation.hexPreview(short))
        val big = AapNavigation.whole(0x8009, ByteArray(1000))
        assertTrue(AapNavigation.hexPreview(big).startsWith("size 1000: "))
        assertTrue(AapNavigation.hexPreview(big).endsWith(" (cut)"))
    }
}
