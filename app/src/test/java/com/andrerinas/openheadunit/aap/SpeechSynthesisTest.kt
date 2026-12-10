package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which speech engine says an app's command: the chosen one, else the other one (#71, #100). */
class SpeechSynthesisTest {

    @Test fun theChosenEngineFirstThenTheOther() {
        assertEquals(listOf("google", "pico"), SpeechSynthesis.engineOrder(usePico = false, pico = "pico", google = "google"))
        assertEquals(listOf("pico", "google"), SpeechSynthesis.engineOrder(usePico = true, pico = "pico", google = "google"))
    }

    @Test fun anEngineNotInstalledIsLeftOut() {
        assertEquals(listOf("pico"), SpeechSynthesis.engineOrder(usePico = false, pico = "pico", google = null))
        assertEquals(listOf("google"), SpeechSynthesis.engineOrder(usePico = true, pico = null, google = "google"))
        assertEquals(listOf("google"), SpeechSynthesis.engineOrder(usePico = false, pico = null, google = "google"))
        assertEquals(listOf("pico"), SpeechSynthesis.engineOrder(usePico = true, pico = "pico", google = null))
    }

    @Test fun noEngineNoVoice() {
        assertEquals(emptyList<String>(), SpeechSynthesis.engineOrder(usePico = true, pico = null, google = null))
        assertEquals(emptyList<String>(), SpeechSynthesis.engineOrder(usePico = false, pico = null, google = null))
    }
}
