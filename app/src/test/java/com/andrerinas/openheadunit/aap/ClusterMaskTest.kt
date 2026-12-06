package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #86: the extra map's rounded corners and edge fade, on the cluster only, at their fixed sizes. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ClusterMaskTest {

    @Test fun `on the cluster, 12 px corners and a 12 px fade on the 260 px map`() {
        assertEquals(12f, ClusterVideo.CLUSTER_CORNER)
        assertEquals(12f, ClusterVideo.CLUSTER_FADE)
        assertEquals(12f to 12f, ClusterVideo.mask(260, onCluster = true))
    }

    @Test fun `an app's tile has its own frame, so neither corners nor fade`() {
        assertEquals(0f to 0f, ClusterVideo.mask(260, onCluster = false))
        assertEquals(0f to 0f, ClusterVideo.mask(390, onCluster = false))
    }

    @Test fun `both grow with the picture`() {
        assertEquals(18f to 18f, ClusterVideo.mask(390, onCluster = true))
        assertEquals(6f to 6f, ClusterVideo.mask(130, onCluster = true))
    }

    @Test fun `the sizes once stored by the temporary options are ignored`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences(com.andrerinas.openheadunit.utils.Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
            .putInt("cluster-edge-fade-px", 32).putInt("cluster-corner-px", 0).putBoolean("cluster-edge-fade", false).commit()
        assertEquals(12f to 12f, ClusterVideo.mask(260, onCluster = true))
        assertEquals(emptySet<String>(), com.andrerinas.openheadunit.utils.PhoneProfiles.KEYS
            .intersect(setOf("cluster-edge-fade-px", "cluster-corner-px", "cluster-edge-fade")))
    }
}
