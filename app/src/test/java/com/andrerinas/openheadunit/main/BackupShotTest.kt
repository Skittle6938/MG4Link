package com.andrerinas.openheadunit.main

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.ConfigBackup
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.UsbStickExport
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning
import com.andrerinas.openheadunit.vehicle.GuidedTrips
import com.andrerinas.openheadunit.vehicle.OwnLearning
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.Calendar

/**
 * The configuration's backup in the About tab, as the MG4 panel shows it (1920 × 720, French,
 * dark): its two rows, the file written on the stick, the choice of a backup and of what to put
 * back. Written to app/build/screenshots/.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "fr-w1920dp-h720dp-land-night-mdpi")
class BackupShotTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: org.robolectric.android.controller.ActivityController<DaSettingsActivity>? = null
    private lateinit var stick: File

    private fun wipe() {
        listOf(Settings.PREFS_NAME, "phone_profiles", "phone_identity", "battery_capacity_meter")
            .forEach { app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        File(app.filesDir, "consumption").deleteRecursively()
        ConsumptionLearning.forget()
        OwnLearning.forget()
    }

    @Before fun start() {
        com.andrerinas.openheadunit.utils.PhoneProfiles.sessionEnded(app)
        wipe()
        stick = File(app.cacheDir, "stick").apply { deleteRecursively(); mkdirs() }
        UsbStickExport.simulated = stick
    }

    @After fun close() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        UsbStickExport.simulated = null
        wipe()
    }

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    /** 17 December 2026 at [hour]:[minute], here. */
    private fun at(hour: Int, minute: Int): Long =
        Calendar.getInstance().apply { clear(); set(2026, Calendar.DECEMBER, 17, hour, minute) }.timeInMillis

    /** A car with a phone of its own, 23 trips learned for Maps, 7 for Waze and a few battery measurements. */
    private fun configure() {
        val settings = Settings(app)
        settings.consumptionLearning = true
        settings.otherAppsLearning = true
        app.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit()
            .putBoolean("bt:AA:BB:CC:DD:EE:FF/known", true).putString("bt:AA:BB:CC:DD:EE:FF/name", "Pixel").commit()
        app.getSharedPreferences("battery_capacity_meter", Context.MODE_PRIVATE).edit().putString("samples",
            (0 until 12).joinToString(",", "[", "]") { """{"t":${1_765_000_000_000L + it * 86_400_000L},"k":62.${it % 7},"d":18.0}""" }).commit()
        repeat(23) {
            val header = ConsumptionLearning.tripHeader(app)!!
            val trip = GuidedTrips.drive(GuidedTrips.town(40) + GuidedTrips.motorway(20))
            trip.header.put(ConsumptionLearning.HEADER, header)
            ConsumptionLearning.onTripEnd(app, trip)
        }
        repeat(7) { i ->
            val header = OwnLearning.tripHeader(app)!!
            val minutes = if (i % 2 == 0) GuidedTrips.town(30) + GuidedTrips.motorway(30) else GuidedTrips.town(50) + GuidedTrips.road(10)
            OwnLearning.onTripEnd(app, GuidedTrips.ownTrip(header, minutes, 1.06, 0.95))
        }
    }

    private fun aboutTab(): DaSettingsActivity {
        val activity = Robolectric.buildActivity(DaSettingsActivity::class.java, DaSettingsActivity.intent(app, 5))
            .setup().also { controller = it }.get()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    /** The screen scrolled to the backup's section, drawn. */
    private fun shot(activity: DaSettingsActivity, name: String) {
        val list = activity.findViewById<ViewGroup>(R.id.settings_list)
        val header = all(list).filterIsInstance<TextView>().first { it.text.toString() == activity.getString(R.string.backup_section) }
        val root = activity.window.decorView
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1920, 720)
            shadowOf(Looper.getMainLooper()).idle()
        }
        var y = 0
        var v: View = header
        while (v !== list) {
            y += v.top
            v = v.parent as View
        }
        (list.parent as ScrollView).scrollTo(0, (y - 200).coerceAtLeast(0))
        val bitmap = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File(File("build/screenshots").apply { mkdirs() }, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The screen as it is, dimmed, with [dialog] over it in the middle, as the car shows a popup. */
    private fun popupShot(activity: DaSettingsActivity, dialog: android.app.Dialog, name: String, width: Int = 1250) {
        val root = activity.window.decorView
        val bitmap = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        root.draw(canvas)
        canvas.drawColor(0x99000000.toInt())
        val decor = dialog.window!!.decorView
        repeat(2) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue("${decor.measuredHeight} px", decor.measuredHeight <= 720)
        canvas.save()
        canvas.translate((1920 - decor.measuredWidth) / 2f, (720 - decor.measuredHeight) / 2f)
        decor.draw(canvas)
        canvas.restore()
        File(File("build/screenshots").apply { mkdirs() }, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun backup() {
        configure()
        val activity = aboutTab()
        val titles = all(activity.findViewById(R.id.settings_list)).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(activity.getString(R.string.backup_save) in titles)
        assertTrue(activity.getString(R.string.backup_restore) in titles)
        shot(activity, "backup_about.png")

        // Saved: where, and what else the file holds.
        val file = ConfigBackup.save(app, at(16, 20))!!
        popupShot(activity, activity.showBackupSaved(file), "backup_saved.png")
        ShadowDialog.getLatestDialog().dismiss()

        // One backup: what it holds, both parts ticked.
        val found = ConfigBackup.found(app)
        assertEquals(1, found.size)
        val restore = activity.showRestore(found[0])
        shadowOf(Looper.getMainLooper()).idle()
        popupShot(activity, restore, "backup_restore.png")
        // Nothing ticked: nothing to restore.
        val boxes = all(restore.window!!.decorView).filterIsInstance<android.widget.CheckBox>()
        assertEquals(2, boxes.size)
        boxes.forEach { it.isChecked = false }
        assertFalse(restore.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled)
        boxes[0].isChecked = true
        assertTrue(restore.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled)
        restore.dismiss()

        // Several: a list, newest first.
        ConfigBackup.save(app, at(18, 5) + 86_400_000L)
        activity.showBackups(ConfigBackup.found(app), stick = true)
        shadowOf(Looper.getMainLooper()).idle()
        popupShot(activity, ShadowDialog.getLatestDialog(), "backup_pick.png")
        ShadowDialog.getLatestDialog().dismiss()
    }
}
