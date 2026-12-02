package com.andrerinas.openheadunit.main

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.Settings
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** #90: "Settings for each phone", off by default, in the Connection tab; on, the phone to set shows at the top. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "en-w1920dp-h720dp-land-night-mdpi")
class PhoneProfilesSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    @Test fun `the option sits in the Connection tab, off, and turns on`() {
        com.andrerinas.openheadunit.utils.PhoneProfiles.sessionEnded(app)
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        val controller = Robolectric.buildActivity(DaSettingsActivity::class.java, DaSettingsActivity.intent(app, 0)).setup()
        try {
            check(controller.get())
        } finally {
            // A screen left open would be recreated by the next test's theme signal, and fail it.
            controller.pause().stop().destroy()
        }
    }

    private fun check(activity: DaSettingsActivity) {
        shadowOf(Looper.getMainLooper()).idle()
        val title = activity.getString(R.string.dset_phone_profiles)
        val picker = activity.getString(R.string.dset_settings_of)
        assertTrue(all(activity.window.decorView).filterIsInstance<TextView>().none { it.text.toString() == picker })

        val root = activity.window.decorView
        val titleView = all(root).filterIsInstance<TextView>().single { it.id == R.id.row_title && it.text.toString() == title }
        var row: View = titleView
        while (row.findViewById<View>(R.id.row_control) == null) row = row.parent as View
        val buttons = all(row.findViewById(R.id.row_control)).filterIsInstance<MaterialButton>()
        assertEquals(listOf(activity.getString(R.string.dset_no), activity.getString(R.string.dset_yes)), buttons.map { it.text.toString() })

        // What the screen looks like, for the review (#90): app/build/screenshots/phone_profiles_row.png,
        // the list scrolled to the new row.
        val height = 720
        var scroller: View = row
        var top = 0
        while (scroller.parent is View && scroller !is android.widget.ScrollView &&
            scroller !is androidx.core.widget.NestedScrollView) {
            top += scroller.top
            scroller = scroller.parent as View
        }
        scroller.scrollTo(0, (top - 360).coerceAtLeast(0))
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1920, height)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val bmp = Bitmap.createBitmap(1920, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/screenshots").mkdirs()
        File("build/screenshots/phone_profiles_row.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }

        buttons[1].performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(true, Settings(app).phoneProfiles)
        // The page now says whose settings it shows: no phone has connected, so the other phones'.
        val pickerTitle = all(root).filterIsInstance<TextView>().single { it.id == R.id.row_title && it.text.toString() == picker }
        var pickerRow: View = pickerTitle
        while (pickerRow.findViewById<View>(R.id.row_control) == null) pickerRow = pickerRow.parent as View
        assertEquals(activity.getString(R.string.dset_other_phones) + "  ›",
            all(pickerRow.findViewById(R.id.row_control)).filterIsInstance<TextView>().first().text.toString())
    }
}
