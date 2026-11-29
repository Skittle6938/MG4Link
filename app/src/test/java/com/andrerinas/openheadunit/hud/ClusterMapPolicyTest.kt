package com.andrerinas.openheadunit.hud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #77: Android Auto's map on the cluster, only on its navigation page. */
class ClusterMapPolicyTest {
    @Test fun `on the navigation page, screen on, not in reverse`() {
        assertTrue(ClusterMapPolicy.visible(1, 100, 4, true))
        assertFalse(ClusterMapPolicy.visible(2, 100, 4, true)) // media page
        assertFalse(ClusterMapPolicy.visible(null, 100, 4, true))
        assertFalse(ClusterMapPolicy.visible(1, 5_000, 4, true)) // stale page
        assertFalse(ClusterMapPolicy.visible(1, 100, 2, true)) // reverse
        assertFalse(ClusterMapPolicy.visible(1, 100, 4, false))
    }
}
