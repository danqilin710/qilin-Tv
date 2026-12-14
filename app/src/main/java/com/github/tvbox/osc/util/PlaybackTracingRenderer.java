package com.github.tvbox.osc.util;

import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.Clock;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.MediaClock;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Transparent renderer and SampleStream decorators for downstream playback observation. */
public final class PlaybackTracingRenderer implements Renderer {
    private static final long WINDOW_NS = 1_000_000_000L;
    private static final long QUEUE_PROBE_INTERVAL_NS = 100_000_000L;
    private final Renderer delegate;
    private final int rendererIndex;
    private final int trackType;
    private final String rendererName;
    private long streamEpoch;
    private long windowStartNs;
    private long renderCalls, renderTotalNs, renderMaxNs;
    private long sampleReads, emptyReads, formatReads, eosReads, skippedSamples, sampleBytes;
    private long sampleReadMaxNs, lastReadNs, lastReadGapNs, lastSampleTimeUs = C.TIME_UNSET;
    private int lastReadResult = Integer.MIN_VALUE;
    private long lastQueueProbeNs;
    private boolean queueProbeSupported;
    private String queueProbeStatus = "not_sampled";
    private int queueReadIndex = -1, queueWriteIndex = -1, queueRemainingSamples = -1;
    private int queueMinRemainingSamples = -1, emptyReadQueueSamplesMin = -1;
    private long queueUnreadMinTimeUs = C.TIME_UNSET, queueUnreadMaxTimeUs = C.TIME_UNSET;
    private long queueUnreadTimestampSpanUs = C.TIME_UNSET, queueSnapshotNs;
    private long queueProbeCount, emptyReadCountWithQueueSnapshot;

    public PlaybackTracingRenderer(Renderer delegate, int rendererIndex) {
        this.delegate = delegate;
        this.rendererIndex = rendererIndex;
        this.trackType = delegate.getTrackType();
        this.rendererName = sanitize(delegate.getName());
    }

    public static Renderer[] wrapAll(Renderer[] renderers) {
        Renderer[] wrapped = new Renderer[renderers.length];
        for (int i = 0; i < renderers.length; i++) wrapped[i] = new PlaybackTracingRenderer(renderers[i], i);
        return wrapped;
    }

    private static String sanitize(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9_.:-]", "_");
    }

    private SampleStream observe(SampleStream stream) {
        return stream == null || stream instanceof ObservedSampleStream
                ? stream : new ObservedSampleStream(stream);
    }

    @Override
    public void enable(RendererConfiguration configuration, androidx.media3.common.Format[] formats,
                       SampleStream stream, long positionUs, boolean joining,
                       boolean mayRenderStartOfStream, long startPositionUs, long offsetUs,
                       MediaSource.MediaPeriodId mediaPeriodId) throws ExoPlaybackException {
        resetStreamWindow("enable");
        delegate.enable(configuration, formats, observe(stream), positionUs, joining,
                mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId);
    }

    @Override
    public void replaceStream(androidx.media3.common.Format[] formats, SampleStream stream,
                              long startPositionUs, long offsetUs,
                              MediaSource.MediaPeriodId mediaPeriodId) throws ExoPlaybackException {
        resetStreamWindow("replace_stream");
        delegate.replaceStream(formats, observe(stream), startPositionUs, offsetUs, mediaPeriodId);
    }

    @Override
    public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
        long startedNs = PlaybackTraceLog.nowNs();
        try {
            delegate.render(positionUs, elapsedRealtimeUs);
        } finally {
            long costNs = Math.max(0L, PlaybackTraceLog.nowNs() - startedNs);
            renderCalls++;
            renderTotalNs += costNs;
            renderMaxNs = Math.max(renderMaxNs, costNs);
            try { emitWindowIfDue(); } catch (Throwable ignored) { }
        }
    }

    private void emitWindowIfDue() {
        if (trackType != C.TRACK_TYPE_AUDIO && trackType != C.TRACK_TYPE_VIDEO) return;
        long nowNs = PlaybackTraceLog.nowNs();
        if (windowStartNs == 0L) { windowStartNs = nowNs; return; }
        if (nowNs - windowStartNs < WINDOW_NS) return;

        long producedUs = PlaybackTraceLog.latestProducedTimeUs(trackType);
        long leadUs = producedUs >= 0 && lastSampleTimeUs != C.TIME_UNSET
                ? producedUs - lastSampleTimeUs : C.TIME_UNSET;
        long readingUs = safeReadingPositionUs();
        long clockUs = safeClockPositionUs();
        PlaybackTraceLog.event("renderer_window",
                "rendererIndex=" + rendererIndex + " renderer=" + rendererName
                + " trackType=" + trackType + " streamEpoch=" + streamEpoch + " state=" + delegate.getState()
                + " ready=" + delegate.isReady() + " ended=" + delegate.isEnded()
                + " readingPositionUs=" + readingUs + " mediaClockPositionUs=" + clockUs
                + " renderCalls=" + renderCalls + " renderTotalNs=" + renderTotalNs
                + " renderMaxNs=" + renderMaxNs + " sampleReads=" + sampleReads
                + " emptyReads=" + emptyReads + " formatReads=" + formatReads
                + " eosReads=" + eosReads + " skippedSamples=" + skippedSamples
                + " sampleBytes=" + sampleBytes + " lastSampleTimeUs=" + lastSampleTimeUs
                + " lastReadGapNs=" + lastReadGapNs + " readDataMaxNs=" + sampleReadMaxNs
                + " producerLatestTimeUs=" + producedUs + " producerLeadUsEstimate=" + leadUs
                + " lastReadResult=" + lastReadResult
                + " queueProbe=" + queueProbeStatus + " queueProbeSupported=" + queueProbeSupported
                + " queueReadIndex=" + queueReadIndex + " queueWriteIndex=" + queueWriteIndex
                + " queueRemainingSamples=" + queueRemainingSamples
                + " queueMinRemainingSamples=" + queueMinRemainingSamples
                + " queueUnreadMinTimeUs=" + queueUnreadMinTimeUs
                + " queueUnreadMaxTimeUs=" + queueUnreadMaxTimeUs
                + " queueUnreadTimestampSpanUs=" + queueUnreadTimestampSpanUs
                + " queueSnapshotNs=" + queueSnapshotNs
                + " queueSnapshotAgeNs=" + (queueSnapshotNs == 0L ? -1L : Math.max(0L, nowNs - queueSnapshotNs))
                + " queueProbeCount=" + queueProbeCount
                + " emptyReadCountWithQueueSnapshot=" + emptyReadCountWithQueueSnapshot
                + " emptyReadQueueSamplesMin=" + emptyReadQueueSamplesMin
                + " windowNs=" + (nowNs - windowStartNs));
        resetWindow();
        windowStartNs = nowNs;
    }

    private long safeReadingPositionUs() {
        try { return delegate.getReadingPositionUs(); } catch (Throwable ignored) { return C.TIME_UNSET; }
    }

    private long safeClockPositionUs() {
        try {
            MediaClock clock = delegate.getMediaClock();
            return clock == null ? C.TIME_UNSET : clock.getPositionUs();
        } catch (Throwable ignored) { return C.TIME_UNSET; }
    }

    private void resetStreamWindow(String reason) {
        resetWindow();
        lastSampleTimeUs = C.TIME_UNSET;
        streamEpoch++;
        PlaybackTraceLog.resetProducerProgress(trackType);
        PlaybackTraceLog.event("renderer_stream_reset", "rendererIndex=" + rendererIndex
                + " renderer=" + rendererName + " trackType=" + trackType
                + " streamEpoch=" + streamEpoch + " reason=" + reason);
    }

    private void resetWindow() {
        windowStartNs = 0L;
        renderCalls = renderTotalNs = renderMaxNs = 0L;
        sampleReads = emptyReads = formatReads = eosReads = skippedSamples = sampleBytes = 0L;
        sampleReadMaxNs = lastReadNs = lastReadGapNs = 0L;
        lastReadResult = Integer.MIN_VALUE;
        queueMinRemainingSamples = -1;
        emptyReadQueueSamplesMin = -1;
        queueProbeCount = emptyReadCountWithQueueSnapshot = 0L;
        lastQueueProbeNs = queueSnapshotNs = 0L;
        queueProbeSupported = false;
        queueProbeStatus = "not_sampled";
        queueReadIndex = queueWriteIndex = queueRemainingSamples = -1;
        queueUnreadMinTimeUs = queueUnreadMaxTimeUs = C.TIME_UNSET;
        queueUnreadTimestampSpanUs = C.TIME_UNSET;
    }

    private void recordRead(int result, DecoderInputBuffer buffer, long costNs, SampleStream stream) {
        int previousReadResult = lastReadResult;
        lastReadResult = result;
        sampleReadMaxNs = Math.max(sampleReadMaxNs, costNs);
        long nowNs = PlaybackTraceLog.nowNs();
        if (lastReadNs != 0L) lastReadGapNs = Math.max(0L, nowNs - lastReadNs);
        lastReadNs = nowNs;
        if (result == C.RESULT_NOTHING_READ) emptyReads++;
        boolean firstEmptyReadInRun = result == C.RESULT_NOTHING_READ
                && previousReadResult != C.RESULT_NOTHING_READ;
        if (firstEmptyReadInRun || lastQueueProbeNs == 0L
                || nowNs - lastQueueProbeNs >= QUEUE_PROBE_INTERVAL_NS) {
            recordQueueSnapshot(stream, nowNs, result == C.RESULT_NOTHING_READ);
        }
        if (result == C.RESULT_FORMAT_READ) formatReads++;
        else if (result == C.RESULT_BUFFER_READ && buffer != null) {
            if (buffer.isEndOfStream()) eosReads++;
            else {
                sampleReads++;
                lastSampleTimeUs = buffer.timeUs;
                ByteBuffer data = buffer.data;
                if (data != null) sampleBytes += Math.max(0, data.position());
            }
        }
    }

    private void recordQueueSnapshot(SampleStream stream, long nowNs, boolean emptyRead) {
        PlaybackSampleQueueProbe.Snapshot snapshot = PlaybackSampleQueueProbe.capture(stream, nowNs);
        lastQueueProbeNs = nowNs;
        queueProbeStatus = snapshot.status;
        queueProbeSupported = snapshot.supported;
        queueProbeCount++;
        queueSnapshotNs = snapshot.sampledAtNs;
        if (snapshot.supported) {
            queueReadIndex = snapshot.readIndex;
            queueWriteIndex = snapshot.writeIndex;
            queueRemainingSamples = snapshot.remainingSamples;
            queueUnreadMinTimeUs = snapshot.unreadMinTimeUs;
            queueUnreadMaxTimeUs = snapshot.unreadMaxTimeUs;
            queueUnreadTimestampSpanUs = snapshot.unreadTimestampSpanUs;
            queueMinRemainingSamples = queueMinRemainingSamples < 0
                    ? snapshot.remainingSamples : Math.min(queueMinRemainingSamples, snapshot.remainingSamples);
            if (emptyRead) {
                emptyReadCountWithQueueSnapshot++;
                emptyReadQueueSamplesMin = emptyReadQueueSamplesMin < 0
                        ? snapshot.remainingSamples : Math.min(emptyReadQueueSamplesMin, snapshot.remainingSamples);
            }
        }
    }

    private final class ObservedSampleStream implements SampleStream {
        private final SampleStream stream;
        ObservedSampleStream(SampleStream stream) { this.stream = stream; }
        @Override public boolean isReady() { return stream.isReady(); }
        @Override public void maybeThrowError() throws IOException { stream.maybeThrowError(); }
        @Override public int readData(FormatHolder holder, DecoderInputBuffer buffer, int flags) {
            long startedNs = PlaybackTraceLog.nowNs();
            int result = stream.readData(holder, buffer, flags);
            try { recordRead(result, buffer, Math.max(0L, PlaybackTraceLog.nowNs() - startedNs), stream); }
            catch (Throwable ignored) { }
            return result;
        }
        @Override public int skipData(long positionUs) {
            int skipped = stream.skipData(positionUs);
            try {
                skippedSamples += Math.max(0, skipped);
                if (skipped > 0) recordQueueSnapshot(stream, PlaybackTraceLog.nowNs(), false);
            } catch (Throwable ignored) { }
            return skipped;
        }
    }

    @Override public void disable() { delegate.disable(); }
    @Override public void enableMayRenderStartOfStream() { delegate.enableMayRenderStartOfStream(); }
    @Override public RendererCapabilities getCapabilities() { return delegate.getCapabilities(); }
    @Override public MediaClock getMediaClock() { return delegate.getMediaClock(); }
    @Override public String getName() { return delegate.getName(); }
    @Override public long getReadingPositionUs() { return delegate.getReadingPositionUs(); }
    @Override public int getState() { return delegate.getState(); }
    @Override public SampleStream getStream() { return delegate.getStream(); }
    @Override public int getTrackType() { return delegate.getTrackType(); }
    @Override public boolean hasReadStreamToEnd() { return delegate.hasReadStreamToEnd(); }
    @Override public void init(int index, PlayerId playerId, Clock clock) { delegate.init(index, playerId, clock); }
    @Override public boolean isCurrentStreamFinal() { return delegate.isCurrentStreamFinal(); }
    @Override public boolean isEnded() { return delegate.isEnded(); }
    @Override public boolean isReady() { return delegate.isReady(); }
    @Override public void maybeThrowStreamError() throws IOException { delegate.maybeThrowStreamError(); }
    @Override public void release() { delegate.release(); }
    @Override public void reset() { delegate.reset(); }
    @Override public void resetPosition(long positionUs, boolean sampleStreamIsResetToKeyFrame) throws ExoPlaybackException {
        resetStreamWindow("position_reset");
        delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame);
    }
    @Override public boolean supportsResetPositionWithoutKeyFrameReset(long positionUs) {
        return delegate.supportsResetPositionWithoutKeyFrameReset(positionUs);
    }
    @Override public void setCurrentStreamFinal() { delegate.setCurrentStreamFinal(); }
    @Override public void setPlaybackSpeed(float currentSpeed, float targetSpeed) throws ExoPlaybackException {
        delegate.setPlaybackSpeed(currentSpeed, targetSpeed);
    }
    @Override public void setTimeline(Timeline timeline) { delegate.setTimeline(timeline); }
    @Override public void start() throws ExoPlaybackException { delegate.start(); }
    @Override public void stop() { delegate.stop(); }
    @Override public void handleMessage(int messageType, Object message) throws ExoPlaybackException {
        delegate.handleMessage(messageType, message);
    }
}
