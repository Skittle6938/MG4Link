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

import com.andrerinas.openheadunit.aap.AapService;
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
    /** Leaves time for the install result's message before the old process ends. */
    static final long END_OLD_PROCESS_MS = 1_000L;
    static final long FINISH_UPDATE_MS = 3_000L;

    /** The APK this process was started from: each install puts the new one in another folder. */
    private static volatile String startedFrom;
    static Runnable endProcess = () -> Process.killProcess(Process.myPid());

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
        try {
            android.app.ActivityManager am = context.getSystemService(android.app.ActivityManager.class);
            for (android.app.ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) {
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
