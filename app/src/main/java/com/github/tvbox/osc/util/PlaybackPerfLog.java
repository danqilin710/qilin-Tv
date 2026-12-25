package com.github.tvbox.osc.util;

import android.os.SystemClock;
import android.util.Log;
import com.github.tvbox.osc.base.App;

/**
 * Diagnostic-only playback timing log.
 * Emits fixed stage names and numeric outcomes only; never logs URLs, headers,
 * cookies, titles, tokens, or other user/content identifiers.
 */
public final class PlaybackPerfLog {
    private static final String TAG = "QILIN_PLAYBACK_PERF";
    private static final String PREFS = "qilin_playback_runtime_diagnostics";
    private static final String KEY_EVENTS = "events";
    private static final int MAX_EVENTS_CHARS = 12000;
    private static final boolean ANDROID_RUNTIME = isAndroidRuntime();

    private PlaybackPerfLog() {
    }

    public static long start() {
        return elapsedRealtime();
    }

    public static void log(String stage, long startedAt, String result) {
        long elapsed = Math.max(0L, elapsedRealtime() - startedAt);
        writeLog("stage=" + stage + " elapsedMs=" + elapsed
                + (result == null || result.isEmpty() ? "" : " result=" + result));
    }

    public static void event(String stage, String result) {
        writeLog("stage=" + stage
                + (result == null || result.isEmpty() ? "" : " result=" + result));
    }

    private static long elapsedRealtime() {
        // Keep Android's sleep-inclusive monotonic clock in production. Local
        // JVM unit tests use the host monotonic clock because android.jar
        // contains mock methods that throw when invoked.
        return ANDROID_RUNTIME
                ? SystemClock.elapsedRealtime()
                : System.nanoTime() / 1_000_000L;
    }

    private static void writeLog(String message) {
        if (!ANDROID_RUNTIME) return;
        Log.d(TAG, message);
        try {
            android.content.SharedPreferences prefs = App.getInstance()
                    .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
            String next = prefs.getString(KEY_EVENTS, "") + System.currentTimeMillis() + " " + message + "\n";
            if (next.length() > MAX_EVENTS_CHARS) {
                next = next.substring(next.length() - MAX_EVENTS_CHARS);
                int firstBreak = next.indexOf('\n');
                if (firstBreak >= 0 && firstBreak + 1 < next.length()) next = next.substring(firstBreak + 1);
            }
            prefs.edit().putString(KEY_EVENTS, next).apply();
        } catch (Throwable ignored) {
            // Diagnostics must never interfere with playback.
        }
    }

    private static boolean isAndroidRuntime() {
        String vmName = System.getProperty("java.vm.name", "");
        String runtimeName = System.getProperty("java.runtime.name", "");
        return "Dalvik".equalsIgnoreCase(vmName)
                || runtimeName.toLowerCase(java.util.Locale.ROOT).contains("android");
    }
}
