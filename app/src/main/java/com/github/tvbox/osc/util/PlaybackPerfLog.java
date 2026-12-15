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

    /** Correlation fingerprint only: never emits a URL, query, header, or token. */
    public static String urlKey(String url) {
        if (url == null || url.isEmpty()) return "none";
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                out.append(String.format(java.util.Locale.ROOT, "%02x", digest[i] & 0xff));
            }
            return out.toString();
        } catch (Throwable ignored) {
            return "unavailable";
        }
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
            Log.d(TAG, message);
        }
    }

    private static boolean isAndroidRuntime() {
        String vmName = System.getProperty("java.vm.name", "");
        String runtimeName = System.getProperty("java.runtime.name", "");
        return "Dalvik".equalsIgnoreCase(vmName)
                || runtimeName.toLowerCase(java.util.Locale.ROOT).contains("android");
    }
}
