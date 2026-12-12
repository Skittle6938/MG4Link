package com.andrerinas.openheadunit.aap.protocol.messages

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VersionRequestTest {
    @Test fun `the default request asks for 7_0`() {
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 7, 0, 0), Messages.versionRequest)
        assertArrayEquals(Messages.versionRequest, Messages.versionRequest(null))
    }

    @Test fun `a test version is asked for as major and minor`() {
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 7, 0, 0), Messages.versionRequest("7.0"))
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 5, 0, 1), Messages.versionRequest(" 5.1 "))
    }

    @Test fun `a version that cannot be read falls back to the default`() {
        for (bad in listOf("", "7", "7.0.1", "a.b", "0.5", "300.1", "-1.2", "7.256")) {
            assertNull(bad, Messages.parseVersion(bad))
            assertArrayEquals(bad, Messages.versionRequest, Messages.versionRequest(bad))
        }
        assertEquals(7 to 0, Messages.parseVersion("7.0"))
    }
}
