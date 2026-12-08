package com.andrerinas.openheadunit.utils

import android.app.Application
import android.net.Uri
import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.oneOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

/**
 * #100: the voice's store page is built from Aptoide's answer, read over the network. Whatever the
 * answer, nothing throws, and the link opened is always a page of Aptoide's own site.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], manifest = Config.NONE)
class GoogleVoicePropertyTest {

    private val chars = "abcz09-_./:@?#%&= \\\"'\n{}[]éÄ".toList()

    private fun text(r: Random, max: Int) = String(CharArray(r.intIn(0..max)) { r.oneOf(chars) })

    /** Aptoide's answer with any page name, or any text at all. */
    private fun answer(r: Random): String = when (r.nextInt(4)) {
        0 -> text(r, 80)
        1 -> JSONObject().put("data", JSONObject().put("uname", r.intIn(-5..5))).toString()
        else -> JSONObject().put("info", JSONObject().put("status", "OK"))
            .put("data", JSONObject().put("package", GoogleVoice.PACKAGE).put("uname", text(r, 40))).toString()
    }

    @Test fun `whatever Aptoide answers, the page opened is on Aptoide's own site`() {
        forAll(::answer, cases = 3_000) { json ->
            val uname = GoogleVoice.unameFrom(json) ?: GoogleVoice.FALLBACK_UNAME
            val page = Uri.parse(GoogleVoice.aptoidePage(uname))
            assertEquals("https", page.scheme)
            assertEquals("$uname.en.aptoide.com", page.host)
            assertEquals("/app", page.path)
            assertTrue(page.query == null && page.fragment == null && page.userInfo == null)
        }
    }

    @Test fun `a plain page name comes through as it is`() {
        val plain = "abcdefghijklmnopqrstuvwxyz0123456789-".toList()
        forAll({ r -> String(CharArray(r.intIn(1..40)) { r.oneOf(plain) }) }) { uname ->
            assertEquals(uname, GoogleVoice.unameFrom(JSONObject().put("data", JSONObject().put("uname", uname)).toString()))
        }
    }
}
