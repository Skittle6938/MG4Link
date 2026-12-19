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
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.CompatibilityReport
import com.andrerinas.openheadunit.vehicle.BatteryCapacityResolver
import com.andrerinas.openheadunit.vehicle.ConsumptionExport
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning
import com.andrerinas.openheadunit.vehicle.GuidedTrips
import org.junit.After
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

/**
 * The two consumption learnings in the Google Maps tab, advanced options on, as the MG4 panel shows
 * them (1920 × 720, French, dark): off, only their switches; on, a line each and their popups with
 * what they learned and their actions (#114). Written to app/build/screenshots/.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "fr-w1920dp-h720dp-land-night-mdpi")
class LearningShotTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: org.robolectric.android.controller.ActivityController<DaSettingsActivity>? = null

    @After fun close() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        ConsumptionLearning.forget()
        com.andrerinas.openheadunit.vehicle.OwnLearning.forget()
        File(app.filesDir, "consumption").deleteRecursively()
    }

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    private fun mapsTab(prepare: (Settings) -> Unit): DaSettingsActivity {
        com.andrerinas.openheadunit.utils.PhoneProfiles.sessionEnded(app)
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "consumption").deleteRecursively()
        ConsumptionLearning.forget()
        com.andrerinas.openheadunit.vehicle.OwnLearning.forget()
        prepare(Settings(app))
        val activity = Robolectric.buildActivity(DaSettingsActivity::class.java, DaSettingsActivity.intent(app, 4))
            .setup().also { controller = it }.get()
        shadowOf(Looper.getMainLooper()).idle()
        activity.findViewById<View>(R.id.settings_advanced).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun titles(activity: DaSettingsActivity): List<String> =
        all(activity.findViewById(R.id.settings_list)).filterIsInstance<TextView>().filter { it.id == R.id.row_title }.map { it.text.toString() }

    /** The screen scrolled to the learning's section, [below] further down, drawn. */
    private fun shot(activity: DaSettingsActivity, name: String, below: Int = 0) {
        val list = activity.findViewById<ViewGroup>(R.id.settings_list)
        val section = activity.getString(R.string.learn_section_maps)
        val header = all(list).filterIsInstance<TextView>().first { it.text.toString() == section }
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
        (list.parent as ScrollView).scrollTo(0, (y - 16 + below).coerceAtLeast(0))
        val bitmap = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun learningOff() {
        val activity = mapsTab {
            it.consumptionLearning = false
            it.otherAppsLearning = false
        }
        // Off: the switches alone.
        val names = titles(activity)
        assertTrue(activity.getString(R.string.learn_option) in names)
        assertTrue(activity.getString(R.string.learn_other_option) in names)
        assertTrue(activity.getString(R.string.learn_margin) !in names)
        assertTrue(activity.getString(R.string.learn_state) !in names)
        shot(activity, "learning_off.png")
    }

    /** The screen as it is, dimmed, with [dialog] over it in the middle, as the car shows a popup. */
    private fun popupShot(activity: DaSettingsActivity, dialog: android.app.Dialog, name: String, width: Int = (1920 * 0.98f).toInt()) {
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
        canvas.save()
        canvas.translate((1920 - decor.measuredWidth) / 2f, (720 - decor.measuredHeight) / 2f)
        decor.draw(canvas)
        canvas.restore()
        File(File("build/screenshots").apply { mkdirs() }, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The learning's popup shows all of it on the car's screen: nothing hidden below, no scrolling. */
    private fun fitsWhole(dialog: android.app.Dialog) {
        val scroll = all(dialog.window!!.decorView).filterIsInstance<ScrollView>().first()
        val content = scroll.getChildAt(0)
        assertTrue("${content.height} px in ${scroll.height} px", content.height <= scroll.height)
    }

    /** The details button of the line that follows [sectionTitle]. */
    private fun details(activity: DaSettingsActivity, sectionTitle: Int): View {
        val list = activity.findViewById<ViewGroup>(R.id.settings_list)
        val views = all(list)
        val header = views.filterIsInstance<TextView>().first { it.text.toString() == activity.getString(sectionTitle) }
        val label = activity.getString(R.string.learn_details)
        return views.drop(views.indexOf(header)).filterIsInstance<android.widget.Button>().first { it.text.toString() == label }
    }

    /**
     * Twelve trips guided by Maps, 20 km in town and 40 on the motorway, and seven guided by Waze
     * (#114): four of town then motorway, three of town then road, on a car whose rolling
     * resistance is 6 % above MG4Link's model and its air drag 5 % below.
     */
    private fun learnTrips(settings: Settings) {
        settings.consumptionLearning = true
        settings.otherAppsLearning = true
        repeat(12) {
            val header = ConsumptionLearning.tripHeader(app)!!
            val trip = GuidedTrips.drive(GuidedTrips.town(40) + GuidedTrips.motorway(20))
            trip.header.put(ConsumptionLearning.HEADER, header)
            ConsumptionLearning.onTripEnd(app, trip)
        }
        repeat(7) { i ->
            val header = com.andrerinas.openheadunit.vehicle.OwnLearning.tripHeader(app)!!
            val minutes = if (i % 2 == 0) GuidedTrips.town(30) + GuidedTrips.motorway(30) else GuidedTrips.town(50) + GuidedTrips.road(10)
            com.andrerinas.openheadunit.vehicle.OwnLearning.onTripEnd(app, GuidedTrips.ownTrip(header, minutes, 1.06, 0.95))
        }
    }

    @Test fun twoLearnings() {
        val activity = mapsTab { learnTrips(it) }
        assertEquals(12, ConsumptionLearning.snapshot(app).learned)
        assertEquals(7, com.andrerinas.openheadunit.vehicle.OwnLearning.snapshot(app).learned)
        val names = titles(activity)
        for (title in listOf(R.string.learn_option, R.string.learn_margin, R.string.learn_other_option))
            assertTrue(activity.getString(title), activity.getString(title) in names)
        // The figures are in the popups, not in the settings.
        assertTrue(activity.getString(R.string.learn_rolling) !in names)
        shot(activity, "learning_two.png")
        shot(activity, "learning_two_2.png", below = 400)
        details(activity, R.string.learn_section_maps).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        popupShot(activity, activity.lastPopup!!, "learning_two_maps.png")
        fitsWhole(activity.lastPopup!!)
        activity.lastPopup!!.dismiss()
        details(activity, R.string.learn_section_other).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        popupShot(activity, activity.lastPopup!!, "learning_two_other.png")
        fitsWhole(activity.lastPopup!!)
        // The speed mix's sheet, from its row: to read, nothing to change.
        val popup = activity.lastPopup!!
        all(popup.window!!.decorView as ViewGroup).filterIsInstance<TextView>()
            .first { it.text.toString().startsWith(activity.getString(R.string.learn_details)) }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertTrue(sheet !== popup)
        popupShot(activity, sheet, "learning_two_mix.png", width = 1250)
        // Lines as far apart as their size wants: Material's line height made them overlap.
        sheet.findViewById<TextView>(android.R.id.message)!!.let { assertTrue("${it.lineHeight}", it.lineHeight >= it.textSize * 1.2f) }
        sheet.dismiss()
        popup.dismiss()
    }

    @Test fun learningExport() {
        val activity = mapsTab { learnTrips(it) }
        // The export, for a car as the compatibility report's screenshot shows one.
        val battery = BatteryCapacityResolver.Resolved(49f, BatteryCapacityResolver.Source.CAR, 51, 96.5f,
            BatteryCapacityResolver.Source.MEASURED, 47.3f)
        val export = ConsumptionExport.build(ConsumptionLearning.snapshot(app), ConsumptionLearning.entries(app),
            ConsumptionExport.Car("SWI69-29958-1100R45", "EH32_CR EUUK", 16, battery), 2, "FR", "2026-12", "2.3.1-beta10",
            com.andrerinas.openheadunit.vehicle.OwnLearning.both(app).let { (state, entries) ->
                ConsumptionExport.Other(state, entries, com.andrerinas.openheadunit.vehicle.OwnLearning.mixSnapshot(app), 2)
            })
        assertEquals(7, export.getJSONObject("other").getInt("trips"))
        val text = export.toString()
        File(File("build/screenshots").apply { mkdirs() }, "learning_export.json").writeText(export.toString(1))
        val dialog = CompatibilityReport.dialog(activity, export.toString(1), R.string.learn_share, text, R.string.learn_share_copied,
            qrDp = ConsumptionExport.QR_DP)
        dialog.show()
        largeTitle(dialog)
        shadowOf(Looper.getMainLooper()).idle()
        // The QR code sharp: 3 screen pixels per module, shown unscaled.
        val qr = (dialog.findViewById<android.widget.ImageView>(R.id.img_report_qr)!!.drawable as android.graphics.drawable.BitmapDrawable).bitmap
        assertEquals(3 * com.andrerinas.openheadunit.utils.QrCodeGenerator.modules(text), qr.width)
        // And it reads back as the export.
        val pixels = IntArray(qr.width * qr.height).also { qr.getPixels(it, 0, qr.width, 0, 0, qr.width, qr.height) }
        val bits = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(com.google.zxing.RGBLuminanceSource(qr.width, qr.height, pixels)))
        assertEquals(text, com.google.zxing.qrcode.QRCodeReader().decode(bits, mapOf(com.google.zxing.DecodeHintType.PURE_BARCODE to true)).text)
        // The whole dialog fits the car's screen.
        val decor = dialog.window!!.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.UNSPECIFIED))
        assertTrue("${decor.measuredHeight} px", decor.measuredHeight <= 720)
        draw(decor, 1400, decor.measuredHeight, "learning_export.png")
        dialog.dismiss()
    }

    /** A dialog's window, drawn at [width] × [height]. */
    private fun draw(view: View, width: Int, height: Int, name: String) {
        repeat(2) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(File("build/screenshots").apply { mkdirs() }, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
