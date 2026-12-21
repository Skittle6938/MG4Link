package com.andrerinas.openheadunit.ota;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import com.andrerinas.openheadunit.App;
import com.andrerinas.openheadunit.aap.protocol.proto.Control;
import com.andrerinas.openheadunit.connection.CommManager;
import com.andrerinas.openheadunit.utils.AppLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Installs the downloaded APK with a PackageInstaller session, as MG4Dash does on the car.
 *
 * The session carries INSTALL_INTERNAL, the flag behind {@code pm install -f}: without it the MG4
 * refuses non-system apps on the internal storage, which is why the previous session fallback
 * failed. Android checks the signature itself. MG4Link's own update also carries
 * INSTALL_DONT_KILL_APP: Android 9 lets the app run again while it still compiles the new code, and
 * a process of the system uid started then (MG4Dash binding the map tile) compiles the same file
 * at the same time, which left it unusable: ClassNotFoundException at every start. So this process
 * stays up during the install, and {@link OtaPackageReplacedReceiver} restarts it afterwards. {@code pm install} is only a fallback when the session cannot be
 * created.
 */
final class OtaInstaller {

    private static final String TAG = "DiAuto_OTA";
    /** PackageManager.INSTALL_INTERNAL, hidden. */
    private static final int INSTALL_INTERNAL = 0x00000010;
    /** PackageManager.INSTALL_DONT_KILL_APP, hidden. */
    private static final int INSTALL_DONT_KILL_APP = 0x00001000;
    private static final long PRE_UPDATE_BYEBYE_TIMEOUT_MS = 1_500L;
    private static final long PRE_UPDATE_BYEBYE_SETTLE_MS = 200L;

    private OtaInstaller() {
    }

    static void install(Context context, File apk) throws Exception {
        validateApk(context, apk);

        if (Build.VERSION.SDK_INT >= 26
                && !context.getPackageManager().canRequestPackageInstalls()
                && !isSystemUid()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            settings.setData(Uri.parse("package:" + context.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(settings);
            throw new IllegalStateException("unknown sources permission required");
        }

        closeActiveSessionBeforeUpdate(context);
        OtaPackageReplacedReceiver.markUpdateFromScreen(context);
        try {
            installWithSession(context, apk, context.getPackageName(), OtaInstallResultReceiver.ACTION_INSTALL_RESULT);
            Log.i(TAG, "PackageInstaller session committed, size=" + apk.length());
            return;
        } catch (Throwable t) {
            Log.w(TAG, "session install failed: " + t.getMessage());
            if (!isSystemUid()) {
                OtaPackageReplacedReceiver.clearUpdateFromScreen(context);
                throw t instanceof Exception ? (Exception) t : new IllegalStateException(t);
            }
        }
        try {
            installWithPm(apk);
        } catch (Exception e) {
            OtaPackageReplacedReceiver.clearUpdateFromScreen(context);
            throw e;
        }
    }

    private static boolean isSystemUid() {
        return Process.myUid() == Process.SYSTEM_UID;
    }

    /**
     * Closes any active Android Auto session with a clean ByeBye (DEVICE_SWITCH) before the
     * package installer replaces the app and restarts this process (#115). Without it, a phone
     * behind a wireless adapter keeps streaming on the old session across the app restart.
     */
    private static void closeActiveSessionBeforeUpdate(Context context) {
        try {
            CommManager comm = App.Companion.provide(context).getCommManager();
            if (!comm.isConnected()) return;
            AppLog.INSTANCE.i("OTA: closing active Android Auto session before install (ByeBye DEVICE_SWITCH)");
            comm.disconnectForLinkLoss(
                    PRE_UPDATE_BYEBYE_TIMEOUT_MS,
                    Control.ByeByeReason.DEVICE_SWITCH,
                    true);
            Thread.sleep(PRE_UPDATE_BYEBYE_SETTLE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            Log.w(TAG, "pre-update ByeBye failed (continuing install): " + t.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private static void validateApk(Context context, File apk) throws Exception {
        PackageManager pm = context.getPackageManager();
        // GET_SIGNATURES as well: Android 9, the car's, only reads an archive's certificates with it.
        PackageInfo info = pm.getPackageArchiveInfo(apk.getAbsolutePath(),
                PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
        if (info == null || info.packageName == null) {
            throw new IllegalStateException("PackageManager cannot parse APK");
        }
        if (!context.getPackageName().equals(info.packageName)) {
            throw new IllegalStateException("APK package mismatch: " + info.packageName);
        }
        long newCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        PackageInfo installed = pm.getPackageInfo(context.getPackageName(),
                PackageManager.GET_SIGNING_CERTIFICATES);
        long oldCode = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
        if (newCode <= oldCode) {
            throw new IllegalStateException("APK versionCode " + newCode + " is not newer than " + oldCode);
        }
        // The SHA-256 comes from the same release as the APK: it proves integrity, not who signed
        // it. Android checks the signature again on install; this refuses a foreign APK before it
        // reaches the installer or, for the system UID, pm.
        if (!sameSigners(signers(info), signers(installed))) {
            throw new SecurityException("APK is not signed by the installed app's certificate");
        }
        Log.i(TAG, "APK ok versionName=" + info.versionName + " versionCode=" + newCode);
    }

    /** The certificates that signed the APK's contents; empty when unsigned or unreadable. */
    @SuppressWarnings("deprecation")
    private static List<byte[]> signers(PackageInfo info) {
        android.content.pm.Signature[] certs = info.signingInfo != null
                ? info.signingInfo.getApkContentsSigners() : info.signatures;
        List<byte[]> out = new ArrayList<>();
        if (certs != null) {
            for (android.content.pm.Signature s : certs) out.add(s.toByteArray());
        }
        return out;
    }

    /** True when both hold the same, non-empty set of certificates, in any order. */
    static boolean sameSigners(List<byte[]> a, List<byte[]> b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        return keys(a).equals(keys(b));
    }

    private static Set<String> keys(List<byte[]> certs) {
        Set<String> out = new HashSet<>();
        for (byte[] c : certs) out.add(Arrays.toString(c));
        return out;
    }

    static void installWithSession(Context context, File apk, String packageName, String resultAction) throws Exception {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(packageName);
        params.setSize(apk.length());
        params.setInstallLocation(PackageInfo.INSTALL_LOCATION_INTERNAL_ONLY);
        if (isSystemUid()) {
            try {
                Field flags = PackageInstaller.SessionParams.class.getField("installFlags");
                boolean self = packageName.equals(context.getPackageName());
                flags.setInt(params, flags.getInt(params) | INSTALL_INTERNAL | (self ? INSTALL_DONT_KILL_APP : 0));
            } catch (Throwable t) {
                Log.w(TAG, "INSTALL_INTERNAL flag: " + t.getMessage());
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(sessionId);
        try {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            Intent callback = new Intent(context, OtaInstallResultReceiver.class);
            callback.setAction(resultAction);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(context, sessionId, callback, flags);
            session.commit(pi.getIntentSender());
            session = null; // commit owns it
        } finally {
            if (session != null) {
                try {
                    session.abandon();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void installWithPm(File apk) throws Exception {
        // -r replace, -f internal storage, --dont-kill as the session (see the class comment).
        java.lang.Process process = new ProcessBuilder("pm", "install", "-r", "-f", "--dont-kill", apk.getAbsolutePath())
                .redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (out.length() > 0) out.append('\n');
                out.append(line);
            }
        }
        int code = process.waitFor();
        String result = out.toString().trim();
        Log.i(TAG, "pm install exit=" + code + " output=" + result);
        if (code != 0 || !result.toLowerCase(java.util.Locale.US).contains("success")) {
            throw new IllegalStateException(result.isEmpty() ? ("pm install exit " + code) : result);
        }
    }
}
