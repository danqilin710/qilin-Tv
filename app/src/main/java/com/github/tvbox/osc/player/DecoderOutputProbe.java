package com.github.tvbox.osc.player;

import android.annotation.SuppressLint;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.analytics.AnalyticsListener;

/**
 * Lightweight Media3 decoder/output probe.
 *
 * This observes public AnalyticsListener callbacks only. It deliberately does not
 * claim per-output-buffer dequeue/process/release visibility; that requires
 * instrumenting MediaCodecRenderer itself (the later, heavier B path).
 */
@SuppressLint("UnsafeOptInUsageError")
public final class DecoderOutputProbe implements AnalyticsListener {
    private static final String TAG = "QILIN_DECODER_PROBE";

    private final long sessionId = SystemClock.elapsedRealtimeNanos();

    private String audioDecoder = "unknown";
    private String videoDecoder = "unknown";

    private static String safe(String value) {
        return value == null ? "unknown" : value.replace(' ', '_');
    }

    private void event(String name, EventTime eventTime, String details) {
        long monoNs = SystemClock.elapsedRealtimeNanos();
        long playbackPositionMs = eventTime == null ? -1L : eventTime.currentPlaybackPositionMs;
        long eventRealtimeMs = eventTime == null ? -1L : eventTime.realtimeMs;
        Log.i(TAG, "mono_ns=" + monoNs
                + " session=" + sessionId
                + " event=" + name
                + " event_realtime_ms=" + eventRealtimeMs
                + " playback_position_ms=" + playbackPositionMs
                + " audio_decoder=" + safe(audioDecoder)
                + " video_decoder=" + safe(videoDecoder)
                + " " + details);
    }

    private static String counters(DecoderCounters counters) {
        if (counters == null) {
            return "counters=unavailable";
        }
        counters.ensureUpdated();
        return "decoder_init=" + counters.decoderInitCount
                + " decoder_release=" + counters.decoderReleaseCount
                + " queued_input=" + counters.queuedInputBufferCount
                + " rendered_output=" + counters.renderedOutputBufferCount
                + " skipped_input=" + counters.skippedInputBufferCount
                + " skipped_output=" + counters.skippedOutputBufferCount
                + " dropped_input=" + counters.droppedInputBufferCount
                + " dropped_output_total=" + counters.droppedBufferCount
                + " max_consecutive_dropped=" + counters.maxConsecutiveDroppedBufferCount;
    }

    @Override
    public void onAudioDecoderInitialized(EventTime eventTime, String decoderName,
            long initializedTimestampMs, long initializationDurationMs) {
        audioDecoder = decoderName;
        event("AUDIO_DECODER_INIT", eventTime,
                "decoder=" + safe(decoderName)
                        + " initialized_ms=" + initializedTimestampMs
                        + " init_duration_ms=" + initializationDurationMs);
    }

    @Override
    public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
            long initializedTimestampMs, long initializationDurationMs) {
        videoDecoder = decoderName;
        event("VIDEO_DECODER_INIT", eventTime,
                "decoder=" + safe(decoderName)
                        + " initialized_ms=" + initializedTimestampMs
                        + " init_duration_ms=" + initializationDurationMs);
    }

    @Override
    public void onAudioDecoderReleased(EventTime eventTime, String decoderName) {
        event("AUDIO_DECODER_RELEASE", eventTime, "decoder=" + safe(decoderName));
        audioDecoder = "unknown";
    }

    @Override
    public void onVideoDecoderReleased(EventTime eventTime, String decoderName) {
        event("VIDEO_DECODER_RELEASE", eventTime, "decoder=" + safe(decoderName));
        videoDecoder = "unknown";
    }

    @Override
    public void onAudioEnabled(EventTime eventTime, DecoderCounters decoderCounters) {
        event("AUDIO_RENDERER_ENABLED", eventTime, counters(decoderCounters));
    }

    @Override
    public void onAudioDisabled(EventTime eventTime, DecoderCounters decoderCounters) {
        event("AUDIO_RENDERER_DISABLED", eventTime, counters(decoderCounters));
    }

    @Override
    public void onVideoEnabled(EventTime eventTime, DecoderCounters decoderCounters) {
        event("VIDEO_RENDERER_ENABLED", eventTime, counters(decoderCounters));
    }

    @Override
    public void onVideoDisabled(EventTime eventTime, DecoderCounters decoderCounters) {
        event("VIDEO_RENDERER_DISABLED", eventTime, counters(decoderCounters));
    }

    @Override
    public void onAudioUnderrun(EventTime eventTime, int bufferSize,
            long bufferSizeMs, long elapsedSinceLastFeedMs) {
        event("AUDIO_UNDERRUN", eventTime,
                "buffer_size=" + bufferSize
                        + " buffer_size_ms=" + bufferSizeMs
                        + " elapsed_since_last_feed_ms=" + elapsedSinceLastFeedMs);
    }

    @Override
    public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
        event("VIDEO_DROPPED_FRAMES", eventTime,
                "dropped_frames=" + droppedFrames + " interval_ms=" + elapsedMs);
    }

    @Override
    public void onVideoFrameProcessingOffset(EventTime eventTime,
            long totalProcessingOffsetUs, int frameCount) {
        event("VIDEO_FRAME_PROCESSING_OFFSET", eventTime,
                "total_offset_us=" + totalProcessingOffsetUs
                        + " frame_count=" + frameCount
                        + " average_offset_us="
                        + (frameCount == 0 ? 0 : totalProcessingOffsetUs / frameCount));
    }

    @Override
    public void onAudioCodecError(EventTime eventTime, Exception audioCodecError) {
        event("AUDIO_CODEC_ERROR", eventTime,
                "error=" + String.valueOf(audioCodecError));
    }

    @Override
    public void onVideoCodecError(EventTime eventTime, Exception videoCodecError) {
        event("VIDEO_CODEC_ERROR", eventTime,
                "error=" + String.valueOf(videoCodecError));
    }
}
