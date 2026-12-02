package com.andrerinas.openheadunit.main

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.Settings
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #86: the extra map's size in dpi and its edge fade, in the Display tab with the advanced options on. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w1920dp-h720dp-land-night-mdpi")
class ExtraMapSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    private var controller: org.robolectric.android.controller.ActivityController<DaSettingsActivity>? = null

    /** A screen left open would be recreated by the next test's theme signal, and fail it. */
    @org.junit.After fun close() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    /** The Display tab with its advanced options open, after [prepare] set the settings. */
    private fun displayTab(prepare: (Settings) -> Unit): DaSettingsActivity {
        // No phone session left over from another test: the settings shown are the car's.
        com.andrerinas.openheadunit.utils.PhoneProfiles.sessionEnded(app)
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        prepare(Settings(app))
        val activity = Robolectric.buildActivity(DaSettingsActivity::class.java, DaSettingsActivity.intent(app, 1))
            .setup().also { controller = it }.get()
        shadowOf(Looper.getMainLooper()).idle()
        // The switch under the tabs shows the advanced options on every page.
        activity.findViewById<View>(R.id.settings_advanced).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    /** The value shown by the row titled [title], or null when the row is not shown. */
    private fun value(activity: DaSettingsActivity, title: Int): TextView? {
        val text = activity.getString(title)
        val titleView = all(activity.window.decorView).filterIsInstance<TextView>()
            .firstOrNull { it.id == R.id.row_title && it.text.toString() == text } ?: return null
        var row: View = titleView
        while (row.findViewById<View>(R.id.row_control) == null) row = row.parent as View
        return all(row.findViewById(R.id.row_control)).filterIsInstance<TextView>().first()
    }

    /** The list a value row opened, by its items' text, and a click on the item [pick]. */
    private fun pickFromList(pick: String? = null): List<String> {
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val rows = all(dialog.window!!.decorView).filterIsInstance<android.widget.RadioButton>()
        val items = rows.map { it.text.toString() }
        if (pick != null) {
            rows[items.indexOf(pick)].performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        return items
    }

    /** The choice buttons of the row titled [title], or null when the row is not shown. */
    private fun choices(activity: DaSettingsActivity, title: Int): List<MaterialButton>? {
        val text = activity.getString(title)
        val titleView = all(activity.window.decorView).filterIsInstance<TextView>()
            .firstOrNull { it.id == R.id.row_title && it.text.toString() == text } ?: return null
        var row: View = titleView
        while (row.findViewById<View>(R.id.row_control) == null) row = row.parent as View
        return all(row.findViewById(R.id.row_control)).filterIsInstance<MaterialButton>()
    }

    /** The choice painted in the accent colour. */
    private fun selected(activity: DaSettingsActivity, buttons: List<MaterialButton>): String {
        val accent = ContextCompat.getColor(activity, R.color.da_accent)
        return buttons.single { it.backgroundTintList?.defaultColor == accent }.text.toString()
    }

    @Test fun `the cluster map's size is in dpi, 100 by default, and its fade is on`() {
        val activity = displayTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_CLUSTER }
        val size = value(activity, R.string.dset_cluster_map_size)!!
        assertEquals("100 dpi  ›", size.text.toString())
        size.performClick()
        assertEquals(listOf("80 dpi", "100 dpi", "110 dpi", "120 dpi (standard)", "140 dpi", "160 dpi (standard)", "200 dpi", "240 dpi"),
            pickFromList())
        assertEquals(activity.getString(R.string.dset_yes), selected(activity, choices(activity, R.string.dset_cluster_fade)!!))
    }

    @Test fun `a density picked for the cluster is kept for the cluster only`() {
        val activity = displayTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_CLUSTER }
        value(activity, R.string.dset_cluster_map_size)!!.performClick()
        pickFromList("120 dpi (standard)")
        assertEquals(120, Settings(app).clusterMapDpi)
        assertEquals(160, Settings(app).tileMapDpi)
        assertEquals("120 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
    }

    @Test fun `turning the fade off is kept`() {
        val activity = displayTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_CLUSTER }
        val no = activity.getString(R.string.dset_no)
        choices(activity, R.string.dset_cluster_fade)!!.single { it.text.toString() == no }.performClick()
        assertEquals(false, Settings(app).clusterEdgeFade)
    }

    @Test fun `in an app's tile the size starts at 160 dpi and there is no fade`() {
        val activity = displayTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_DASH }
        assertEquals("160 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
        assertNull(choices(activity, R.string.dset_cluster_fade))
    }

    @Test fun `without the extra map, neither row shows`() {
        val activity = displayTab { it.extraMap = false }
        assertNull(value(activity, R.string.dset_cluster_map_size))
        assertNull(choices(activity, R.string.dset_cluster_fade))
    }

    @Test fun `with settings for each phone, the page shows and changes the chosen phone's own`() {
        val activity = displayTab {
            it.extraMap = true
            it.mapTarget = Settings.MAP_TARGET_CLUSTER
            it.phoneProfiles = true
        }
        // No phone has connected yet: the other phones' settings.
        assertEquals(activity.getString(R.string.dset_other_phones) + "  ›",
            value(activity, R.string.dset_settings_of)!!.text.toString())
        value(activity, R.string.dset_cluster_map_size)!!.performClick()
        pickFromList("140 dpi")
        // Not the car's live settings: the other phones' own.
        assertEquals(100, Settings(app).clusterMapDpi)
        assertEquals(140, com.andrerinas.openheadunit.utils.PhoneProfiles
            .settingsOf(app, com.andrerinas.openheadunit.utils.PhoneProfiles.OTHERS).clusterMapDpi)
        assertEquals("140 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
    }
}
