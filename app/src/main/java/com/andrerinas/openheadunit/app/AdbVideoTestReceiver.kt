package com.andrerinas.openheadunit.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Sets the video test options from ADB, to compare them without going through the settings
 * screen, which cannot be reached while a session holds the screen:
 *
 *   adb shell am broadcast -a com.allgo.app.androidauto.VIDEO_TEST \
 *     -n com.allgo.app.androidauto/com.andrerinas.openheadunit.app.AdbVideoTestReceiver \
 *     --ei resolutionId 2 --ez lowLatency true
 *   (or --es language en, for the README screenshots)
 *
 * Guarded by android.permission.DUMP in the manifest, which only the ADB shell and the system
 * hold. Applies at the next connection, like the settings screen.
 */
class AdbVideoTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = Settings(context)
        // Opens MG4Link's settings for screenshots (--ei openSettingsTab N); the screen is not
        // exported and the projection only opens it with a two-finger tap.
        if (intent.hasExtra("openSettingsTab")) {
            context.startActivity(com.andrerinas.openheadunit.main.DaSettingsActivity
                .intent(context, intent.getIntExtra("openSettingsTab", 0))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (intent.hasExtra("resolutionId")) {
            val id = intent.getIntExtra("resolutionId", settings.resolutionId)
            if (Settings.Resolution.values().any { it.id == id }) settings.resolutionId = id
        }
        if (intent.hasExtra("lowLatency")) {
            settings.debugVideoLowLatency = intent.getBooleanExtra("lowLatency", false)
        }
        // App language for the README screenshots (e.g. "en"; "" = the car's language).
        intent.getStringExtra("language")?.let {
            com.andrerinas.openheadunit.utils.LocaleHelper.setScreenshotLanguage(context, it)
        }
        // Side strip over Android Auto, as SideMarginReceiver gets from other apps (#69).
        if (intent.hasExtra("reserveRight") || intent.hasExtra("reserveLeft")) {
            val side = if (intent.hasExtra("reserveLeft")) com.andrerinas.openheadunit.aap.SideMargins.Side.LEFT
                else com.andrerinas.openheadunit.aap.SideMargins.Side.RIGHT
            val px = intent.getIntExtra(if (side == com.andrerinas.openheadunit.aap.SideMargins.Side.LEFT) "reserveLeft" else "reserveRight", 0)
            com.andrerinas.openheadunit.aap.SideMargins.request("adb", side, px,
                com.andrerinas.openheadunit.utils.HeadUnitScreenConfig.getUsableWidth())
            com.andrerinas.openheadunit.aap.SideMargins.apply(context, "ADB test")
        }
        // A sentence for the phone's assistant, as AssistantCommandReceiver gets it from other apps
        // (#71): --es say "Play Michael Jackson on YouTube Music" or --es navigate "Gare de Lyon",
        // [--es lang fr] [--ez speakReply true]
        if (intent.hasExtra("say") || intent.hasExtra("navigate")) {
            com.andrerinas.openheadunit.aap.AssistantCommand.request(context,
                com.andrerinas.openheadunit.aap.AssistantCommand.Command(
                    phrase = intent.getStringExtra("say"),
                    label = intent.getStringExtra("navigate"),
                    language = intent.getStringExtra("lang"),
                    speakReply = intent.getBooleanExtra("speakReply", false)))
        }
        // Hear the speech engine on the car's speakers: --es previewSay "Navigue vers la gare de Lyon"
        // [--es lang fr] [--es engine com.google.android.tts]
        intent.getStringExtra("previewSay")?.let { phrase ->
            com.andrerinas.openheadunit.aap.SpeechSynthesis.preview(context,
                intent.getStringExtra("lang") ?: java.util.Locale.getDefault().language, phrase,
                intent.getStringExtra("engine"))
        }
        // The guidance voice's rate (#85), from the next connection: --ez guidanceHigh true (48 kHz,
        // as the car's own Android Auto) or false (16 kHz). --ez voiceCapture true keeps the next
        // voices as WAV files (Download/OpenHeadunitLogs/voice), as test mode does.
        if (intent.hasExtra("guidanceHigh")) {
            settings.guidanceHighQuality = intent.getBooleanExtra("guidanceHigh", true)
            com.andrerinas.openheadunit.aap.GuidanceLog.i("test: high quality set to ${settings.guidanceHighQuality}")
        }
        if (intent.hasExtra("voiceCapture")) {
            com.andrerinas.openheadunit.decoder.VoiceCapture.forced = intent.getBooleanExtra("voiceCapture", false)
            com.andrerinas.openheadunit.aap.GuidanceLog.i("test: voice capture ${com.andrerinas.openheadunit.decoder.VoiceCapture.forced}")
        }
        // Car intent (test): --es carIntent <uri> asks the phone to navigate there, once the service
        // is declared (Settings.Global mg4link_test_car_intent = 1, then a new connection).
        // --ez carIntentBack true sends the final destination followed before the first test, as
        // text; --ez carIntentWhere true logs whether the route is still the one from before.
        val probe = com.andrerinas.openheadunit.aap.CarIntentProbe
        val carUri = intent.getStringExtra("carIntent")
            ?: if (intent.getBooleanExtra("carIntentBack", false)) {
                probe.savedFinalDestination()?.let { "google.navigation:q=" + android.net.Uri.encode(it) }
                    .also { if (it == null) AppLog.i("CarIntent: no route kept from before the test") }
            } else null
        if (carUri != null) {
            val app = com.andrerinas.openheadunit.App.instance
            val comm = app?.let { com.andrerinas.openheadunit.App.provide(it).commManager }
            if (!probe.declared || comm == null || !comm.isConnected) {
                AppLog.i("CarIntent: not sent (declared=${probe.declared}, opened=${probe.opened}, connected=${comm?.isConnected})")
            } else {
                probe.saveRouteOnce()
                comm.send(probe.navigate(carUri))
                AppLog.i("CarIntent: navigate sent (${carUri.substringBefore(':')}, ${carUri.length} chars, opened=${probe.opened}, ${probe.describe()})")
            }
        }
        if (intent.getBooleanExtra("carIntentWhere", false)) AppLog.i("CarIntent: ${probe.describe()}")
        // EV trip settings for Maps (test): --ei evTripMinCharger 30 [--ei evTripDestination 20]
        // sends sensor 26 now; 0 leaves Maps' default. Lost at the next connection.
        if (intent.hasExtra("evTripMinCharger") || intent.hasExtra("evTripDestination")) {
            val tripSettings = com.andrerinas.openheadunit.aap.protocol.messages.EvTripSettingsEvent.Settings(
                minChargerArrivalPercent = intent.getIntExtra("evTripMinCharger", 0),
                destinationArrivalPercent = intent.getIntExtra("evTripDestination", 0))
            val app = com.andrerinas.openheadunit.App.instance
            val comm = app?.let { com.andrerinas.openheadunit.App.provide(it).commManager }
            if (comm == null || !comm.isConnected) {
                AppLog.i("EvTripSettings: not sent (not connected)")
            } else {
                comm.send(com.andrerinas.openheadunit.aap.protocol.messages.EvTripSettingsEvent(tripSettings))
                AppLog.i("EvTripSettings: sent $tripSettings")
            }
        }
        clusterTest(context, intent, settings)
        AppLog.i("ADB video test: resolutionId=${settings.resolutionId} lowLatency=${settings.debugVideoLowLatency}")
    }

    /**
     * The cluster map in a tile (#77), without the app that lends it: --ei clusterW W --ei clusterH H
     * declares that tile size from the next connection ([--ez clusterReconnect true] connects again
     * now), --ei nightMode N sets the night mode setting, and --ez clusterGrab true saves the next whole decoded frame as a PNG
     * (Android/data/<package>/files/cluster/), to see what the phone drew and where. Read back in
     * logcat under MG4LinkCluster; on the phone, "dumpsys display" gives the size Maps draws.
     */
    private fun clusterTest(context: Context, intent: Intent, settings: Settings) {
        val w = intent.getIntExtra("clusterW", 0)
        val h = intent.getIntExtra("clusterH", 0)
        if (w > 0 && h > 0) {
            settings.tileWidth = w
            settings.tileHeight = h
            settings.clusterRefusals = 0
            com.andrerinas.openheadunit.aap.ClusterLog.i("test: tile size set to ${w}x$h")
        }
        // The night mode setting, sent to the phone at once: --ei nightMode 0 (like the car), 1 (day),
        // 2 (night) or 8 (sun). The map declared with the automatic theme follows it with no reconnection.
        if (intent.hasExtra("nightMode")) {
            Settings.NightMode.fromInt(intent.getIntExtra("nightMode", 0))?.let { mode ->
                com.andrerinas.openheadunit.aap.ClusterLog.i("test: night mode setting ${settings.nightMode} -> $mode")
                settings.nightMode = mode
                context.sendBroadcast(Intent(com.andrerinas.openheadunit.aap.AapService.ACTION_REQUEST_NIGHT_MODE_UPDATE)
                    .setPackage(context.packageName))
            }
        }
        if (intent.getBooleanExtra("clusterGrab", false)) com.andrerinas.openheadunit.aap.ClusterVideo.grab(context.applicationContext)
        if (intent.getBooleanExtra("clusterReconnect", false)) {
            com.andrerinas.openheadunit.aap.ProjectionReconnect.reconnect(context, "a cluster map test")
        }
    }
}
