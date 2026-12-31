package com.andrerinas.openheadunit.ota

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class OtaReleaseFetcherTest {

    private fun cmp(a: String, b: String) = OtaReleaseFetcher.compareVersions(a, b)

    @Test
    fun `numbers compare numerically`() {
        assertTrue(cmp("1.9.10", "1.9.9") > 0)
        assertTrue(cmp("v1.9.7-beta0", "1.9.6-fix.1-debug") > 0)
    }

    @Test
    fun `a final version beats its betas`() {
        assertTrue(cmp("1.9.7", "1.9.7-beta3-debug") > 0)
        assertTrue(cmp("1.9.7-beta3", "1.9.7-debug") < 0)
    }

    @Test
    fun `betas follow their number`() {
        assertTrue(cmp("1.9.7-beta1", "1.9.7-beta0-debug") > 0)
        assertTrue(cmp("1.9.7-beta10", "1.9.7-beta9") > 0)
    }

    @Test
    fun `build suffixes are ignored`() {
        assertEquals(0, cmp("1.9.7-beta0", "1.9.7-beta0-debug"))
        assertEquals(0, cmp("1.9.7", "1.9.7-debug"))
        assertEquals(0, cmp("1.9.7", "1.9.7-phone-debug"))
        // A release built locally ("-dev") is the same version as the published one.
        assertEquals(0, cmp("2.3.0", "2.3.0-dev"))
        assertTrue(cmp("2.3.1-beta1", "2.3.0-dev") > 0)
        assertEquals(0, cmp("2.3.1-beta1", "2.3.1-beta1-phone-dev"))
    }

    @Test
    fun `only bare MG4Link release tags are accepted`() {
        assertTrue(OtaReleaseFetcher.isMg4LinkReleaseTag("v2.3.3"))
        assertTrue(OtaReleaseFetcher.isMg4LinkReleaseTag("v2.3.3-beta4"))
        assertTrue(OtaReleaseFetcher.isMg4LinkReleaseTag("2.4.0"))
        assertTrue(OtaReleaseFetcher.isMg4LinkReleaseTag("V3.0.0-beta1"))

        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag("carplay-v0.1.0-beta1"))
        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag("carplay-v3.0.0"))
        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag("mg4play-v0.1.0"))
        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag("pico-tts-1.0"))
        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag(""))
        assertFalse(OtaReleaseFetcher.isMg4LinkReleaseTag(null))
    }

    @Test
    fun `companion releases are ignored even if their version looks higher`() {
        val releases = JSONArray()
            .put(JSONObject().put("tag_name", "carplay-v9.0.0").put("prerelease", false))
            .put(JSONObject().put("tag_name", "mg4play-v0.1.0").put("prerelease", false))
            .put(JSONObject().put("tag_name", "pico-tts-9.0").put("prerelease", false))
            .put(JSONObject().put("tag_name", "v2.3.3-beta4").put("prerelease", true))
            .put(JSONObject().put("tag_name", "v2.3.2").put("prerelease", false))

        val stable = OtaReleaseFetcher.selectGitHubRelease(releases, false)
        assertNotNull(stable)
        assertEquals("v2.3.2", stable?.getString("tag_name"))

        val beta = OtaReleaseFetcher.selectGitHubRelease(releases, true)
        assertNotNull(beta)
        assertEquals("v2.3.3-beta4", beta?.getString("tag_name"))
    }

    @Test
    fun `companion APK assets are ignored by MG4Link OTA asset selection`() {
        val carPlayOnly = JSONArray()
            .put(JSONObject().put("name", "MG4Play_0.1.0-beta1.apk").put("browser_download_url", "https://example.test/cp.apk"))
            .put(JSONObject().put("name", "carplay-car-release-unsigned.apk").put("browser_download_url", "https://example.test/cp2.apk"))
            .put(JSONObject().put("name", "PicoTTS_1.0.apk").put("browser_download_url", "https://example.test/tts.apk"))
        assertNull(OtaReleaseAssets.selectGitHubApkAsset(carPlayOnly))

        val mixed = JSONArray()
            .put(JSONObject().put("name", "MG4Play_0.1.0-beta1.apk").put("browser_download_url", "https://example.test/cp.apk"))
            .put(JSONObject().put("name", "MG4Link_2.3.3-beta4.apk").put("browser_download_url", "https://example.test/aa.apk"))
        val selected = OtaReleaseAssets.selectGitHubApkAsset(mixed)
        assertNotNull(selected)
        assertEquals("MG4Link_2.3.3-beta4.apk", selected?.name)
    }
}
