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
 * The consumption learning in the Google Maps tab, advanced options on, as the MG4 panel shows it
 * (1920 × 720, French, dark): off, only its switch; on, what it learned and its actions. Written to
 * app/build/screenshots/.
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
        val section = activity.getString(R.string.learn_section)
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
        val activity = mapsTab { it.consumptionLearning = false }
        // Off: the switch alone.
        val names = titles(activity)
        assertTrue(activity.getString(R.string.learn_option) in names)
        assertTrue(activity.getString(R.string.learn_margin) !in names)
        shot(activity, "learning_off.png")
    }

    @Test fun learningOn() {
        val activity = mapsTab { settings ->
            settings.consumptionLearning = true
            // Twelve guided trips of 20 km in town and 40 on the motorway.
            repeat(12) {
                val header = ConsumptionLearning.tripHeader(app)!!
                val trip = GuidedTrips.drive(GuidedTrips.town(40) + GuidedTrips.motorway(20))
                trip.header.put(ConsumptionLearning.HEADER, header)
                ConsumptionLearning.onTripEnd(app, trip)
            }
        }
        assertEquals(12, ConsumptionLearning.snapshot(app).learned)
        val names = titles(activity)
        for (title in listOf(R.string.learn_option, R.string.learn_state, R.string.learn_accuracy, R.string.learn_margin, R.string.learn_rolling,
            R.string.learn_reserve, R.string.learn_pace, R.string.learn_actions, R.string.learn_share))
            assertTrue(activity.getString(title), activity.getString(title) in names)
        shot(activity, "learning_on.png")
        shot(activity, "learning_on_2.png", below = 560)
        shot(activity, "learning_on_3.png", below = 1_000)
        // The export, for a car as the compatibility report's screenshot shows one.
        val battery = BatteryCapacityResolver.Resolved(49f, BatteryCapacityResolver.Source.CAR, 51, 96.5f,
            BatteryCapacityResolver.Source.MEASURED, 47.3f)
        val export = ConsumptionExport.build(ConsumptionLearning.snapshot(app), ConsumptionLearning.entries(app),
            ConsumptionExport.Car("SWI69-29958-1100R45", "EH32_CR EUUK", 16, battery), 2, "FR", "2026-12", "2.3.1-beta10")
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
