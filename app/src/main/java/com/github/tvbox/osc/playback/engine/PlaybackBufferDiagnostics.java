package com.github.tvbox.osc.playback.engine;

import androidx.media3.common.Player;

/** Debug-only timing accumulator for startup buffering and later rebuffer events. */
final class PlaybackBufferDiagnostics {
    static final class Event {
        final String stage;
        final long durationMs;
        final long positionMs;
        final long bufferedAheadMs;
        final int rebufferCount;

        Event(String stage, long durationMs, long positionMs,
                long bufferedAheadMs, int rebufferCount) {
            this.stage = stage;
            this.durationMs = durationMs;
            this.positionMs = positionMs;
            this.bufferedAheadMs = bufferedAheadMs;
            this.rebufferCount = rebufferCount;
        }

        String toLogLine() {
            return "BUFFER_DIAGNOSTIC stage=" + stage
                    + " duration_ms=" + durationMs
                    + " position_ms=" + positionMs
                    + " buffered_ahead_ms=" + bufferedAheadMs
                    + " rebuffer_count=" + rebufferCount;
        }
    }

    static final class Summary {
        final int rebufferCount;
        final long totalRebufferMs;
        final long maxRebufferMs;

        Summary(int rebufferCount, long totalRebufferMs, long maxRebufferMs) {
            this.rebufferCount = rebufferCount;
            this.totalRebufferMs = totalRebufferMs;
            this.maxRebufferMs = maxRebufferMs;
        }

        String toLogLine() {
            return "BUFFER_DIAGNOSTIC stage=PLAYBACK_ENDED"
                    + " rebuffer_count=" + rebufferCount
                    + " total_rebuffer_ms=" + totalRebufferMs
                    + " max_rebuffer_ms=" + maxRebufferMs;
        }
    }

    private long bufferingStartedAtMs = -1L;
    private boolean startupCompleted;
    private int rebufferCount;
    private long totalRebufferMs;
    private long maxRebufferMs;

    void reset() {
        bufferingStartedAtMs = -1L;
        startupCompleted = false;
        rebufferCount = 0;
        totalRebufferMs = 0L;
        maxRebufferMs = 0L;
    }

    Event onPlaybackStateChanged(
            int state, long nowMs, long positionMs, long bufferedPositionMs) {
        if (state == Player.STATE_BUFFERING) {
            if (bufferingStartedAtMs < 0L) bufferingStartedAtMs = nowMs;
            return null;
        }
        if (state != Player.STATE_READY || bufferingStartedAtMs < 0L) return null;

        long duration = Math.max(0L, nowMs - bufferingStartedAtMs);
        bufferingStartedAtMs = -1L;
        String stage;
        if (!startupCompleted) {
            startupCompleted = true;
            stage = "STARTUP_BUFFER_COMPLETE";
        } else {
            stage = "REBUFFER_COMPLETE";
            rebufferCount++;
            totalRebufferMs += duration;
            maxRebufferMs = Math.max(maxRebufferMs, duration);
        }
        return new Event(stage, duration, Math.max(0L, positionMs),
                Math.max(0L, bufferedPositionMs - positionMs), rebufferCount);
    }

    Summary summary() {
        return new Summary(rebufferCount, totalRebufferMs, maxRebufferMs);
    }
}
