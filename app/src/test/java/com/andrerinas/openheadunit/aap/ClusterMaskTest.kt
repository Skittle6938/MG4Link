package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #86: the extra map's rounded corners and edge fade, on the cluster only, the fade by its option. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ClusterMaskTest {

    @Test fun `on the cluster, 12 px corners and the chosen fade on the 260 px map`() {
        assertEquals(12f to 14f, ClusterVideo.mask(260, onCluster = true, fadePx = 14))
        assertEquals(12f to 32f, ClusterVideo.mask(260, onCluster = true, fadePx = 32))
    }

    @Test fun `with the fade turned off, the corners stay`() {
        assertEquals(12f to 0f, ClusterVideo.mask(260, onCluster = true, fadePx = 0))
    }

    @Test fun `an app's tile has its own frame, so neither corners nor fade`() {
        assertEquals(0f to 0f, ClusterVideo.mask(260, onCluster = false, fadePx = 14))
        assertEquals(0f to 0f, ClusterVideo.mask(260, onCluster = false, fadePx = 0))
    }

    @Test fun `both grow with the picture`() {
        assertEquals(18f to 21f, ClusterVideo.mask(390, onCluster = true, fadePx = 14))
    }

    @Test fun `the corners' radius is a choice too, 12 px by default`() {
        assertEquals(listOf(0, 6, 10, 12, 18, 26), ClusterVideo.CORNER_SIZES)
        assertEquals(18f to 14f, ClusterVideo.mask(260, onCluster = true, fadePx = 14, cornerPx = 18))
        assertEquals(0f to 14f, ClusterVideo.mask(260, onCluster = true, fadePx = 14, cornerPx = 0))
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences(com.andrerinas.openheadunit.utils.Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(12, com.andrerinas.openheadunit.utils.Settings(app).clusterCornerPx)
    }

    @Test fun `the fade sizes offered, 14 px by default, the old off kept as none`() {
        assertEquals(listOf(0, 8, 10, 12, 14, 22, 32), ClusterVideo.FADE_SIZES)
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(com.andrerinas.openheadunit.utils.Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(14, com.andrerinas.openheadunit.utils.Settings(app).clusterFadePx)
        prefs.edit().putBoolean("cluster-edge-fade", false).commit()
        assertEquals(0, com.andrerinas.openheadunit.utils.Settings(app).clusterFadePx)
        com.andrerinas.openheadunit.utils.Settings(app).clusterFadePx = 22
        assertEquals(22, com.andrerinas.openheadunit.utils.Settings(app).clusterFadePx)
    }
}
