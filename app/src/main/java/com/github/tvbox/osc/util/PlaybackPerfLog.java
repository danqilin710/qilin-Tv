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

    private PlaybackPerfLog() {
    }

    public static long start() {
        return SystemClock.elapsedRealtime();
    }

    public static void log(String stage, long startedAt, String result) {
        long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startedAt);
        Log.d(TAG, "stage=" + stage + " elapsedMs=" + elapsed
                + (result == null || result.isEmpty() ? "" : " result=" + result));
    }

    public static void event(String stage, String result) {
        Log.d(TAG, "stage=" + stage
                + (result == null || result.isEmpty() ? "" : " result=" + result));
    }
}
