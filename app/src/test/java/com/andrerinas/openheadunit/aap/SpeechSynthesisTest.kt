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

    /** #100: an engine that was not running refused the first call and said the same one seconds later. */
    @Test fun anEngineThatRefusesItsFirstCallIsAskedOnceMore() {
        val asked = mutableListOf<Int>()
        var pauses = 0
        val said = SpeechSynthesis.retrying(2, { pauses++ }) { n -> asked += n; "spoken".takeIf { n == 2 } }
        assertEquals("spoken", said)
        assertEquals(listOf(1, 2), asked)
        assertEquals(1, pauses)
    }

    @Test fun anEngineThatAnswersAtOnceIsNotAskedAgain() {
        var calls = 0
        var pauses = 0
        assertEquals("spoken", SpeechSynthesis.retrying(2, { pauses++ }) { calls++; "spoken" })
        assertEquals(1, calls)
        assertEquals(0, pauses)
    }

    @Test fun anEngineThatNeverAnswersIsLeftAfterTheLastTryWithNoPauseAfterIt() {
        var calls = 0
        var pauses = 0
        assertEquals(null, SpeechSynthesis.retrying<String>(2, { pauses++ }) { calls++; null })
        assertEquals(2, calls)
        assertEquals(1, pauses)
    }
}
