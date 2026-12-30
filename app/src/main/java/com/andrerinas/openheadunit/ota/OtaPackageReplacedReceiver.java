package com.andrerinas.openheadunit.ota;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.andrerinas.openheadunit.App;
import com.andrerinas.openheadunit.aap.AapService;
import com.andrerinas.openheadunit.aap.CarPlayCoexistence;
import com.andrerinas.openheadunit.aap.protocol.proto.Control;
import com.andrerinas.openheadunit.connection.CommManager;
import com.andrerinas.openheadunit.main.MainActivity;

/**
 * After an update: deletes the downloaded APKs and restarts the service; otherwise Android Auto
 * stays down until the next car start. The built-in updater leaves the old process running during
 * the install (see {@link OtaInstaller}): this broadcast comes once the new code is compiled, so
 * that process then ends itself and an alarm does the rest in a new one. After an update started from DiAuto's screen, the
 * screen comes back too. No recompile from here: this process already runs the new code, and a
 * forced dexopt while it is mapped fails on the MG4 and deletes the odex the install produced
 * (the app then runs from the APK).
 */
public final class OtaPackageReplacedReceiver extends BroadcastReceiver {

    private static final String TAG = "DiAuto_OTA";
    private static final String PREFS_NAME = "diauto_ota";
    private static final String KEY_UPDATE_FROM_SCREEN = "updateFromScreenAt";
    private static final long UPDATE_FROM_SCREEN_MS = 10 * 60_000L;
    static final String ACTION_FINISH_UPDATE = "com.andrerinas.openheadunit.OTA_FINISH_UPDATE";
    private static final String KEY_RESTART_PENDING = "restartPending";
    private static final String KEY_DEFER_RUI_RESTART = "deferRuiRestart";
    /** Leaves time for the bye-bye and the install result's message before the old process ends. */
    static final long END_OLD_PROCESS_MS = 1_500L;
    private static final long CLOSE_SESSION_MS = 1_200L;
    static final long FINISH_UPDATE_MS = 3_500L;

    /** The APK this process was started from: each install puts the new one in another folder. */
    private static volatile String startedFrom;
    static Runnable endProcess = () -> Process.killProcess(Process.myPid());

    interface SessionCloser {
        void close(Context context);
    }

    static SessionCloser closeSession = OtaPackageReplacedReceiver::closeSession;

    interface RuiKiller {
        void kill(Context context);
    }

    static RuiKiller killRui = OtaPackageReplacedReceiver::killRuiProcess;

    /**
     * Closes Android Auto with a clean bye-bye before this process ends (#115): without it, a phone
     * behind a wireless adapter keeps the old session across the restart. Only here, once the new
     * version is installed, so that an install that fails leaves Android Auto running.
     */
    private static void closeSession(Context context) {
        new Thread(() -> {
            try {
                CommManager comm = App.Companion.provide(context).getCommManager();
                if (!comm.isConnected()) return;
                Log.i(TAG, "closing Android Auto before the restart");
                comm.disconnectForLinkLoss(CLOSE_SESSION_MS, Control.ByeByeReason.DEVICE_SWITCH, true);
            } catch (Throwable t) {
                Log.w(TAG, "closing Android Auto failed: " + t.getMessage());
            }
        }, "ota-bye-bye").start();
    }

    /** Called when the process starts, before an update can change the application's path. */
    public static void rememberStartPath(Context context) {
        startedFrom = context.getApplicationInfo().sourceDir;
    }

    private static boolean runsReplacedCode(Context context) {
        try {
            String installed = context.getPackageManager()
                    .getApplicationInfo(context.getPackageName(), 0).sourceDir;
            return startedFrom != null && installed != null && !installed.equals(startedFrom);
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static void restartOnNewCode(Context context) {
        context.getSharedPreferences(PREFS_NAME, 0).edit().putBoolean(KEY_RESTART_PENDING, true).commit();
        PendingIntent finish = PendingIntent.getBroadcast(context, 0,
                new Intent(context, OtaPackageReplacedReceiver.class).setAction(ACTION_FINISH_UPDATE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        context.getSystemService(AlarmManager.class).setWindow(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + FINISH_UPDATE_MS, 500L, finish);
        Log.i(TAG, "updated while running: restarting on the new code");
        closeSession.close(context.getApplicationContext());
        new Handler(Looper.getMainLooper()).postDelayed(() -> endProcess.run(), END_OLD_PROCESS_MS);
    }

    /** An update is being installed from the screen: show it again once installed. */
    static void markUpdateFromScreen(Context context) {
        context.getSharedPreferences(PREFS_NAME, 0).edit()
                .putLong(KEY_UPDATE_FROM_SCREEN, System.currentTimeMillis()).commit();
    }

    static void clearUpdateFromScreen(Context context) {
        context.getSharedPreferences(PREFS_NAME, 0).edit().remove(KEY_UPDATE_FROM_SCREEN).apply();
    }

    /**
     * DiAuto carries AllGo's package: the update killed the process rui (the car's Android Auto
     * service) was bound to, and rui does not bind again by itself, so the car stops seeing
     * Android Auto until it restarts. Ending rui's process (same system uid) makes the system start
     * it again, and it binds to this new DiAuto at once.
     */
    private static void restartRui(Context context) {
        if (CarPlayCoexistence.isActive(context)) {
            context.getSharedPreferences(PREFS_NAME, 0).edit()
                    .putBoolean(KEY_DEFER_RUI_RESTART, true).apply();
            Log.i(TAG, "CarPlay is active — deferring com.allgo.rui restart until CarPlay ends");
            return;
        }
        context.getSharedPreferences(PREFS_NAME, 0).edit()
                .remove(KEY_DEFER_RUI_RESTART).apply();
        killRui.kill(context);
    }

    /**
     * Completes a deferred `com.allgo.rui` restart once OEM CarPlay has ended, so the stock
     * Android Auto launcher tile and media card rebind without waiting for a car reboot.
     */
    public static void restartRuiIfDeferred(Context context) {
        if (CarPlayCoexistence.isActive(context)) return;
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, 0);
        if (!prefs.getBoolean(KEY_DEFER_RUI_RESTART, false)) return;
        prefs.edit().remove(KEY_DEFER_RUI_RESTART).apply();
        Log.i(TAG, "CarPlay ended — restarting com.allgo.rui to finish deferred OTA rebind");
        killRui.kill(context);
    }

    private static void killRuiProcess(Context context) {
        try {
            android.app.ActivityManager am = context.getSystemService(android.app.ActivityManager.class);
            if (am == null) return;
            java.util.List<android.app.ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return;
            for (android.app.ActivityManager.RunningAppProcessInfo p : procs) {
                if ("com.allgo.rui".equals(p.processName)) {
                    android.os.Process.killProcess(p.pid);
                    Log.i(TAG, "rui restarted after the update");
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "rui restart failed: " + t.getMessage());
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            if (runsReplacedCode(context)) {
                restartOnNewCode(context);
                return;
            }
        } else if (ACTION_FINISH_UPDATE.equals(intent.getAction())) {
            // The receiver is exported: only the alarm this app set itself counts.
            if (!context.getSharedPreferences(PREFS_NAME, 0).getBoolean(KEY_RESTART_PENDING, false)) return;
            context.getSharedPreferences(PREFS_NAME, 0).edit().remove(KEY_RESTART_PENDING).commit();
        } else {
            return;
        }
        Log.i(TAG, "updated: deleting the downloaded APKs and restarting");
        OtaCleanup.deleteAllOtaApks(context);
        try {
            ContextCompat.startForegroundService(context, new Intent(context, AapService.class));
            Log.i(TAG, "AapService restarted after the update");
        } catch (Throwable t) {
            Log.w(TAG, "AapService restart failed: " + t.getMessage());
        }
        restartRui(context);
        long at = context.getSharedPreferences(PREFS_NAME, 0).getLong(KEY_UPDATE_FROM_SCREEN, 0L);
        clearUpdateFromScreen(context);
        if (at > 0L && System.currentTimeMillis() - at < UPDATE_FROM_SCREEN_MS) {
            if (CarPlayCoexistence.isActive(context)) {
                Log.i(TAG, "CarPlay is active — not reopening MG4Link screen over it after OTA");
            } else {
                try {
                    context.startActivity(new Intent(context, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    Log.i(TAG, "screen reopened after the update");
                } catch (Throwable t) {
                    Log.w(TAG, "screen reopen failed: " + t.getMessage());
                }
            }
        }
    }
}
