package com.comind;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Saves the reason of the previous abnormal exit (ANR, crash, native crash) to
 * Downloads/CoMind so it can be sent to the developer without a computer.
 * Android keeps these reports itself (API 30+), including the main thread stack for ANRs.
 */
public final class ExitReportDumper {

    private ExitReportDumper() {
    }

    public static void dumpAsync(Context context) {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        new Thread(() -> {
            try {
                dump(context);
            } catch (Throwable ignore) {
            }
        }, "comindExitReport").start();
    }

    private static void dump(Context context) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        List<ApplicationExitInfo> infos = am.getHistoricalProcessExitReasons(null, 0, 5);
        SharedPreferences prefs = context.getSharedPreferences("comind_exit_reports", Context.MODE_PRIVATE);
        long lastSeen = prefs.getLong("last_ts", 0);
        long newest = lastSeen;
        for (ApplicationExitInfo info : infos) {
            if (info.getTimestamp() <= lastSeen) {
                continue;
            }
            newest = Math.max(newest, info.getTimestamp());
            int reason = info.getReason();
            if (reason != ApplicationExitInfo.REASON_ANR && reason != ApplicationExitInfo.REASON_CRASH
                    && reason != ApplicationExitInfo.REASON_CRASH_NATIVE && reason != ApplicationExitInfo.REASON_INITIALIZATION_FAILURE) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("CoMind exit report\n");
            sb.append("time: ").append(new Date(info.getTimestamp())).append('\n');
            sb.append("reason: ").append(reasonName(reason)).append('\n');
            sb.append("description: ").append(info.getDescription()).append('\n');
            sb.append("process: ").append(info.getProcessName()).append('\n');
            sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(", Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n\n");
            if (reason != ApplicationExitInfo.REASON_CRASH_NATIVE) {
                try (InputStream in = info.getTraceInputStream()) {
                    if (in != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        int total = 0;
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        while ((n = in.read(buf)) > 0 && total < 2_000_000) {
                            out.write(buf, 0, n);
                            total += n;
                        }
                        sb.append(out.toString("UTF-8"));
                    }
                }
            }
            write(context, info.getTimestamp(), reasonName(reason), sb.toString());
        }
        prefs.edit().putLong("last_ts", newest).apply();
    }

    private static void write(Context context, long ts, String reason, String text) throws Exception {
        String name = "CoMind-" + reason + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date(ts)) + ".txt";
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CoMind");
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            return;
        }
        try (OutputStream os = resolver.openOutputStream(uri)) {
            if (os != null) {
                os.write(text.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_ANR:
                return "ANR";
            case ApplicationExitInfo.REASON_CRASH:
                return "crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "native-crash";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "init-failure";
            default:
                return "reason" + reason;
        }
    }
}
