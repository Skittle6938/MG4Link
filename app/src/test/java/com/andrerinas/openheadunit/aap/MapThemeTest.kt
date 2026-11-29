package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

/** #77: the theme the extra map is declared with. */
class MapThemeTest {
    @Test fun `always dark on the cluster`() {
        assertEquals(ClusterSinkProbe.THEME_DARK, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_CLUSTER, Settings.MAP_THEME_LIGHT))
        assertEquals(ClusterSinkProbe.THEME_DARK, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_CLUSTER, Settings.MAP_THEME_AUTO))
    }

    @Test fun `in the tile, light or dark as chosen`() {
        assertEquals(ClusterSinkProbe.THEME_LIGHT, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_LIGHT))
        assertEquals(ClusterSinkProbe.THEME_DARK, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_DARK))
    }

    /**
     * Declared automatic, the phone follows the night mode it is sent by itself, with no
     * reconnection (measured 2026-11-29). Declaring light or dark from the night mode of the
     * moment, as before, needed a reconnection at each day/night switch, which cut the sound.
     */
    @Test fun `in the tile, automatic is declared automatic, whatever the night mode`() {
        assertEquals(ClusterSinkProbe.THEME_AUTOMATIC, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, Settings.MAP_THEME_AUTO))
        assertEquals(ClusterSinkProbe.THEME_AUTOMATIC, ClusterSinkProbe.mapTheme(Settings.MAP_TARGET_DASH, null))
        assertEquals(ClusterSinkProbe.THEME_AUTOMATIC, ClusterSinkProbe.mapTheme(null, null))
    }
}
