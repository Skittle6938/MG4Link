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

    @Test fun `on the cluster, 12 px corners and a 14 px fade on the 260 px map`() {
        assertEquals(12f to 14f, ClusterVideo.mask(260, onCluster = true, edgeFade = true))
    }

    @Test fun `with the fade turned off, the corners stay`() {
        assertEquals(12f to 0f, ClusterVideo.mask(260, onCluster = true, edgeFade = false))
    }

    @Test fun `an app's tile has its own frame, so neither corners nor fade`() {
        assertEquals(0f to 0f, ClusterVideo.mask(260, onCluster = false, edgeFade = true))
        assertEquals(0f to 0f, ClusterVideo.mask(260, onCluster = false, edgeFade = false))
    }

    @Test fun `both grow with the picture`() {
        assertEquals(18f to 21f, ClusterVideo.mask(390, onCluster = true, edgeFade = true))
    }
}
