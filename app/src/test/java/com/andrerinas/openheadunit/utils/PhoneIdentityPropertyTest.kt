package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.oneOf
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * #59 as properties: behind a wireless adapter the phone gives no Bluetooth address and often calls
 * itself "Android", and the car's hands-free went to the wrong phone. Whatever the names, the phone
 * found is a paired one, found by the best clue there is, and a generic name never picks one.
 */
class PhoneIdentityPropertyTest {

    private val names = listOf("Pixel 7", "pixel 7", "Galaxy S23", "Android", "android", " Android ", "", "  ", "My phone", "OnePlus")

    private data class Case(val paired: List<Pair<String, String?>>, val label: String?, val deviceName: String?, val learned: String?)

    private fun case(r: Random): Case {
        val paired = List(r.intIn(0..4)) { i -> "AA:BB:CC:DD:EE:0$i" to r.orNull(6) { r.oneOf(names) } }
        val learned = r.orNull(3) { if (r.nextBoolean() && paired.isNotEmpty()) r.oneOf(paired).first.lowercase() else "11:22:33:44:55:66" }
        return Case(paired, r.orNull(4) { r.oneOf(names) }, r.orNull(4) { r.oneOf(names) }, learned)
    }

    @Test fun `the phone found is always a paired one, by the best clue there is`() {
        forAll(::case, cases = 5_000) { (paired, label, deviceName, learned) ->
            val found = PhoneIdentity.resolve(paired, label, deviceName, learned) ?: return@forAll
            assertTrue(paired.any { it.first == found.first })
            val byLabel = !BluetoothHelper.isGenericPhoneName(label) && BluetoothHelper.pairedAddressForName(paired, label) != null
            val byName = !BluetoothHelper.isGenericPhoneName(deviceName) && BluetoothHelper.pairedAddressForName(paired, deviceName) != null
            val expected = when {
                byLabel -> "label"
                byName -> "device name"
                else -> "remembered"
            }
            assertEquals(expected, found.second)
        }
    }

    @Test fun `a generic or ambiguous name alone never picks a phone`() {
        forAll(::case, cases = 5_000) { (paired, label, deviceName, _) ->
            val found = PhoneIdentity.resolve(paired, label, deviceName, null)
            val usable = listOf(label, deviceName).filterNot { BluetoothHelper.isGenericPhoneName(it) }
                .filter { name -> paired.count { it.second?.trim()?.equals(name!!.trim(), ignoreCase = true) == true } == 1 }
            if (usable.isEmpty()) assertNull(found)
        }
    }
}
