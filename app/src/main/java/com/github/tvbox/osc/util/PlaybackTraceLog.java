package com.github.tvbox.osc.util;

import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, privacy-safe playback trace shared by data-source, extractor and renderer events.
 * Logs only timing, thread and numeric playback metadata; never logs URLs or media identifiers.
 */
public final class PlaybackTraceLog {
    private static final String TAG = "QILIN_PLAYBACK_TRACE";
    private static final AtomicLong SESSION_IDS = new AtomicLong();
    private static volatile long activeSessionId;

    private PlaybackTraceLog() {
    }

    public static long beginSession() {
        activeSessionId = SESSION_IDS.incrementAndGet();
        event("session_start", "");
        return activeSessionId;
    }

    public static long sessionId() {
        return activeSessionId;
    }

    public static long nowNs() {
        return SystemClock.elapsedRealtimeNanos();
    }

    public static void event(String event, String fields) {
        StringBuilder line = new StringBuilder(160);
        line.append("session=").append(activeSessionId)
                .append(" event=").append(event)
                .append(" elapsedNs=").append(SystemClock.elapsedRealtimeNanos())
                .append(" thread=").append(Thread.currentThread().getName());
        if (fields != null && !fields.isEmpty()) {
            line.append(' ').append(fields);
        }
        Log.d(TAG, line.toString());
    }
}
