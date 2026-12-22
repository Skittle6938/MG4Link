package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.connection.AccessoryConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundLinkTest {
    private var clock = 0L
    private val logs = mutableListOf<String>()
    private val ends = mutableListOf<Long>()

    /** A phone that takes nothing for [busyMs] on each write, and gives up as USB does at the timeout. */
    private inner class FakePhone(var busyMs: Long = 0, var result: Int? = null) : AccessoryConnection {
        val received = mutableListOf<Byte>()
        var attempts = 0
        override val isSingleMessage = false
        override val isConnected = true
        override suspend fun connect() = true
        override fun disconnect() {}
        override fun recvBlocking(buf: ByteArray, length: Int, timeout: Int, readFully: Boolean) = 0
        override fun sendBlocking(buf: ByteArray, length: Int, timeout: Int): Int {
            attempts++
            result?.let { clock += busyMs; return it }
            if (busyMs > timeout) { clock += timeout; return -1 }
            clock += busyMs
            received += buf.take(length)
            return length
        }
    }

    private fun link(phone: FakePhone, cable: Boolean = true) =
        OutboundLink(phone, cable, { clock }, { logs += it }, { ends += it })

    @Test
    fun `a phone busy for one second loses nothing and keeps the order`() {
        val phone = FakePhone()
        val link = link(phone)
        for (i in 1..5) {
            phone.busyMs = if (i == 3) 1_000 else 0
            assertTrue(link.write(byteArrayOf(i.toByte(), 9), 1))
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), phone.received.toByteArray())
        assertTrue(ends.isEmpty())
        assertEquals(1, logs.size)
        assertTrue(logs[0], logs[0].contains("1000 ms"))
    }

    @Test
    fun `a write that times out ends the session once, at once, and nothing follows it`() {
        val phone = FakePhone(busyMs = 60_000)
        val link = link(phone)
        repeat(3) { assertFalse(link.write(byteArrayOf(1), 1)) }
        assertEquals(1, phone.attempts)
        assertEquals(listOf(0L), ends)
    }

    @Test
    fun `a write refused at once leaves the unplug event time to end the session`() {
        val phone = FakePhone(result = -1)
        assertFalse(link(phone).write(byteArrayOf(1), 1))
        assertEquals(listOf(OutboundLink.UNPLUG_GRACE_MS), ends)
    }

    @Test
    fun `a message that left in part ends the session too`() {
        val phone = FakePhone(busyMs = 2_000, result = 1)
        assertFalse(link(phone).write(byteArrayOf(1, 2, 3), 3))
        assertEquals(listOf(0L), ends)
    }

    @Test
    fun `a failed socket write is left to the socket's reads`() {
        val phone = FakePhone(result = -1)
        val link = link(phone, cable = false)
        assertFalse(link.write(byteArrayOf(1), 1))
        assertFalse(link.write(byteArrayOf(1), 1))
        assertTrue(ends.isEmpty())
        assertEquals(2, phone.attempts)
    }
}
