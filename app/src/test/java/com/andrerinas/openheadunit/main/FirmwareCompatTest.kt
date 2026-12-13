package com.andrerinas.openheadunit.main

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareCompatTest {
    @Test fun `firmwares without wireless Android Auto are recognised, their fixed versions are not`() {
        for (bad in listOf("SWI68-29701-1500R46", "SWI69-29701-1500R21", "SWI131-29701-1500R05",
            "SWI132-29701-1500R29", "SWI165-29701-1500R11")) assertFalse(bad, FirmwareCompat.wirelessWorks(bad))
        for (good in listOf("SWI68-29701-1500R63", "SWI69-29701-1500R45", "SWI132-29701-1500R43", "unknown"))
            assertTrue(good, FirmwareCompat.wirelessWorks(good))
    }
}
