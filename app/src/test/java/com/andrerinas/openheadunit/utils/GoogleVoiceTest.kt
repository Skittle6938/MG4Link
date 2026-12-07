package com.andrerinas.openheadunit.utils

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], manifest = Config.NONE)
class GoogleVoiceTest {
    @Test
    fun readsThePageNameFromAptoidesAnswer() {
        val json = """{"info":{"status":"OK"},"data":{"id":67105706,"package":"com.google.android.tts","uname":"teks-ke-pertuturan-google"}}"""
        assertEquals("teks-ke-pertuturan-google", GoogleVoice.unameFrom(json))
        assertEquals("https://teks-ke-pertuturan-google.en.aptoide.com/app", GoogleVoice.aptoidePage("teks-ke-pertuturan-google"))
    }

    @Test
    fun ignoresAnUnexpectedAnswer() {
        assertNull(GoogleVoice.unameFrom("not json"))
        assertNull(GoogleVoice.unameFrom("""{"data":{}}"""))
        assertNull(GoogleVoice.unameFrom("""{"data":{"uname":"evil.com/x"}}"""))
    }
}
