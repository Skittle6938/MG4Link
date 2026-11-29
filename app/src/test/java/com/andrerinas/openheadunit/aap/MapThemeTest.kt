package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

/** #77: the theme the extra map is declared with. */
class MapThemeTest {
    @Test fun `always dark on the cluster`() {
        assertEquals(2L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_CLUSTER, Settings.MAP_THEME_LIGHT, false))
    }

    @Test fun `in the tile, light, dark, or as night mode says`() {
        assertEquals(1L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_LIGHT, true))
        assertEquals(2L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_DARK, false))
        assertEquals(1L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_AUTO, false))
        assertEquals(2L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_AUTO, true))
        assertEquals(1L, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_AUTO, null))
    }
}
