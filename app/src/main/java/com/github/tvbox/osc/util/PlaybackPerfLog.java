package com.github.tvbox.osc.util;

import android.os.SystemClock;
import android.util.Log;

/**
 * Diagnostic-only playback timing log.
 * Emits fixed stage names and numeric outcomes only; never logs URLs, headers,
 * cookies, titles, tokens, or other user/content identifiers.
 */
public final class PlaybackPerfLog {
    private static final String TAG = "QILIN_PLAYBACK_PERF";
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
        // Playback diagnostics are intentionally silent in host-side unit
        // tests; on-device builds retain the existing Logcat output.
        if (ANDROID_RUNTIME) {
            Log.d(TAG, message + " thread=" + Thread.currentThread().getName() + " tid=" + Thread.currentThread().getId());
        }
    }

    private static boolean isAndroidRuntime() {
        String vmName = System.getProperty("java.vm.name", "");
        String runtimeName = System.getProperty("java.runtime.name", "");
        return "Dalvik".equalsIgnoreCase(vmName)
                || runtimeName.toLowerCase(java.util.Locale.ROOT).contains("android");
    }
}
