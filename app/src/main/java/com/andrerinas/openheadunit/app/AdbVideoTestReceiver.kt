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
        // [--es lang fr] [--es engine com.mg4link.picotts]
        intent.getStringExtra("previewSay")?.let { phrase ->
            com.andrerinas.openheadunit.aap.SpeechSynthesis.preview(context,
                intent.getStringExtra("lang") ?: java.util.Locale.getDefault().language, phrase,
                intent.getStringExtra("engine"))
        }
        clusterExperiment(context, intent, settings)
        AppLog.i("ADB video test: resolutionId=${settings.resolutionId} lowLatency=${settings.debugVideoLowLatency}")
    }

    /**
     * How the cluster display's size is told to the phone (#77): --ei clusterMode N (bits of
     * [com.andrerinas.openheadunit.aap.ClusterExperiment]) [--ei clusterAspect E4]
     * [--ei clusterW W --ei clusterH H] [--ez clusterReconnect true] [--ez clusterLive true]
     * [--ez clusterGrab true]. Read back in logcat under MG4LinkCluster.
     */
    private fun clusterExperiment(context: Context, intent: Intent, settings: Settings) {
        val keys = listOf("clusterMode", "clusterAspect", "clusterW", "clusterH", "clusterReconnect", "clusterLive", "clusterGrab")
        if (keys.none { intent.hasExtra(it) }) return
        if (intent.hasExtra("clusterMode")) settings.clusterExperiment = intent.getIntExtra("clusterMode", 0)
        if (intent.hasExtra("clusterAspect")) settings.clusterPixelAspect = intent.getIntExtra("clusterAspect", 10000)
        val w = intent.getIntExtra("clusterW", 0)
        val h = intent.getIntExtra("clusterH", 0)
        if (w > 0 && h > 0) {
            settings.tileWidth = w
            settings.tileHeight = h
        }
        settings.clusterRefusals = 0
        com.andrerinas.openheadunit.aap.ClusterExperiment.log("experiment set: mode=${settings.clusterExperiment} " +
            "aspectE4=${settings.clusterPixelAspect} tile=${settings.tileWidth}x${settings.tileHeight}")
        if (intent.getBooleanExtra("clusterGrab", false)) com.andrerinas.openheadunit.aap.ClusterVideo.grab(context.applicationContext)
        if (intent.getBooleanExtra("clusterLive", false)) {
            val sent = com.andrerinas.openheadunit.aap.ClusterSinkProbe.pushLive()
            if (!sent) com.andrerinas.openheadunit.aap.ClusterExperiment.log("live: no cluster session")
        }
        if (intent.getBooleanExtra("clusterReconnect", false)) {
            com.andrerinas.openheadunit.aap.ProjectionReconnect.reconnect(context, "a cluster experiment")
        }
    }
}
