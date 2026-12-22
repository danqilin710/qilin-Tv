package com.qilin.playback.engine.media3;

import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.LoadingInfo;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.source.SequenceableLoader;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.Allocator;
import androidx.media3.exoplayer.upstream.Loader;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java9.util.function.Consumer;

/**
 * Single-period progressive VOD adapter backed by the isolated Qilin read engine.
 *
 * <p>Track sample queues are written by the Loader worker and consumed on the playback thread.
 * All DataSource ownership and cancellation is delegated to {@link VodMedia3Loadable}.
 */
@UnstableApi
public final class VodMediaPeriod
        implements MediaPeriod, Loader.Callback<VodMedia3Loadable>, ExtractorOutput {
    private static final int MIN_RETRY_COUNT = 3;

    private final Object trackLock = new Object();
    private final Handler playbackHandler;
    private final Loader loader;
    private final Allocator allocator;
    private final VodPlaybackReadCoordinator readCoordinator;
    private VodRequest request;
    private final ExtractorsFactory extractorsFactory;
    private final Consumer<SeekMap> seekMapListener;
    private final Map<Integer, SampleQueue> queuesById = new LinkedHashMap<>();
    private final Map<Integer, Integer> trackTypesById = new LinkedHashMap<>();
    private final List<SampleQueue> sampleQueues = new ArrayList<>();

    private List<SampleQueue> trackGroupQueues = new ArrayList<>();
    private TrackGroupArray trackGroups = TrackGroupArray.EMPTY;
    private Callback callback;
    private SeekMap seekMap;
    private VodMedia3Loadable currentLoadable;
    private long currentStartPositionUs;
    private long pendingResetPositionUs = C.TIME_UNSET;
    private boolean tracksEnded;
    private boolean prepared;
    private boolean loadingFinished;
    private boolean released;

    public VodMediaPeriod(
            VodPlaybackReadCoordinator readCoordinator,
            VodRequest request,
            ExtractorsFactory extractorsFactory,
            Allocator allocator,
            long startPositionUs,
            Consumer<SeekMap> seekMapListener) {
        this(readCoordinator, request, extractorsFactory, allocator,
                Looper.myLooper(), startPositionUs, seekMapListener);
    }

    public VodMediaPeriod(
            VodPlaybackReadCoordinator readCoordinator,
            VodRequest request,
            ExtractorsFactory extractorsFactory,
            Allocator allocator,
            Looper playbackLooper,
            long startPositionUs,
            Consumer<SeekMap> seekMapListener) {
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.request = Objects.requireNonNull(request, "request");
        this.extractorsFactory = Objects.requireNonNull(extractorsFactory, "extractorsFactory");
        this.allocator = Objects.requireNonNull(allocator, "allocator");
        this.playbackHandler = new Handler(Objects.requireNonNull(playbackLooper, "playbackLooper"));
        this.seekMapListener = Objects.requireNonNull(seekMapListener, "seekMapListener");
        this.loader = new Loader("QilinVodMediaPeriod");
        this.currentStartPositionUs = startPositionUs;
    }

    @Override
    public void prepare(Callback callback, long positionUs) {
        if (released) throw new IllegalStateException("MediaPeriod has been released");
        if (this.callback != null) throw new IllegalStateException("MediaPeriod is already prepared");
        this.callback = Objects.requireNonNull(callback, "callback");
        long startPositionUs = pendingResetPositionUs != C.TIME_UNSET
                ? pendingResetPositionUs : positionUs;
        pendingResetPositionUs = C.TIME_UNSET;
        currentStartPositionUs = startPositionUs;
        startLoading(startPositionUs);
    }

    @Override
    public void maybeThrowPrepareError() throws IOException {
        loader.maybeThrowError(MIN_RETRY_COUNT);
        for (SampleQueue queue : sampleQueuesSnapshot()) queue.maybeThrowError();
    }

    @Override
    public TrackGroupArray getTrackGroups() {
        return trackGroups;
    }

    @Override
    public long selectTracks(
            ExoTrackSelection[] selections,
            boolean[] mayRetainStreamFlags,
            SampleStream[] streams,
            boolean[] streamResetFlags,
            long positionUs) {
        for (int i = 0; i < selections.length; i++) {
            streamResetFlags[i] = false;
            SampleQueue selectedQueue = null;
            if (selections[i] != null) {
                int groupIndex = trackGroups.indexOf(selections[i].getTrackGroup());
                if (groupIndex == C.INDEX_UNSET) {
                    throw new IllegalArgumentException("Track selection does not belong to this period");
                }
                selectedQueue = trackGroupQueues.get(groupIndex);
            }

            TrackSampleStream existing =
                    streams[i] instanceof TrackSampleStream ? (TrackSampleStream) streams[i] : null;
            if (existing != null
                    && (selectedQueue == null
                            || existing.queue != selectedQueue
                            || !mayRetainStreamFlags[i])) {
                streams[i] = null;
                existing = null;
            }

            if (existing == null && selectedQueue != null) {
                selectedQueue.seekTo(positionUs, /* allowTimeBeyondBuffer= */ true);
                streams[i] = new TrackSampleStream(selectedQueue);
                streamResetFlags[i] = true;
            }
        }
        return positionUs;
    }

    @Override
    public void discardBuffer(long positionUs, boolean toKeyframe) {
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            queue.discardTo(positionUs, toKeyframe, /* stopAtReadPosition= */ true);
        }
    }

    @Override
    public long readDiscontinuity() {
        return C.TIME_UNSET;
    }

    @Override
    public long seekToUs(long positionUs) {
        if (!prepared) {
            pendingResetPositionUs = positionUs;
            if (loader.isLoading()) loader.cancelLoading();
            return positionUs;
        }

        boolean allQueuesSeeked = true;
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            if (!queue.seekTo(positionUs, /* allowTimeBeyondBuffer= */ true)) {
                allQueuesSeeked = false;
            }
        }
        if (allQueuesSeeked) {
            currentStartPositionUs = positionUs;
            return positionUs;
        }

        pendingResetPositionUs = positionUs;
        if (loader.isLoading()) {
            // The worker must close its current DataSource before queues are reset.
            loader.cancelLoading();
        } else {
            resetQueues(positionUs);
            pendingResetPositionUs = C.TIME_UNSET;
            startLoading(positionUs);
        }
        return positionUs;
    }

    @Override
    public long getAdjustedSeekPositionUs(long positionUs, SeekParameters seekParameters) {
        SeekMap currentSeekMap = seekMap;
        if (currentSeekMap == null || !currentSeekMap.isSeekable()) return positionUs;
        return currentSeekMap.getSeekPoints(positionUs).first.timeUs;
    }

    @Override
    public long getBufferedPositionUs() {
        if (loadingFinished) return C.TIME_END_OF_SOURCE;
        if (pendingResetPositionUs != C.TIME_UNSET) return pendingResetPositionUs;
        long largestTimestampUs = Long.MIN_VALUE;
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            largestTimestampUs = Math.max(largestTimestampUs, queue.getLargestQueuedTimestampUs());
        }
        return largestTimestampUs == Long.MIN_VALUE
                ? currentStartPositionUs : largestTimestampUs;
    }

    @Override
    public long getNextLoadPositionUs() {
        return loadingFinished ? C.TIME_END_OF_SOURCE : getBufferedPositionUs();
    }

    @Override
    public boolean continueLoading(LoadingInfo loadingInfo) {
        if (released || loader.isLoading() || loader.hasFatalError()) return false;
        if (loadingFinished && pendingResetPositionUs == C.TIME_UNSET) return false;
        long positionUs = pendingResetPositionUs != C.TIME_UNSET
                ? pendingResetPositionUs
                : loadingInfo.playbackPositionUs != C.TIME_UNSET
                        ? loadingInfo.playbackPositionUs : currentStartPositionUs;
        if (pendingResetPositionUs != C.TIME_UNSET) {
            resetQueues(positionUs);
            pendingResetPositionUs = C.TIME_UNSET;
        }
        currentStartPositionUs = positionUs;
        startLoading(positionUs);
        return loader.isLoading();
    }

    @Override
    public boolean isLoading() {
        return loader.isLoading();
    }

    @Override
    public void reevaluateBuffer(long positionUs) {
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            queue.discardTo(positionUs, /* toKeyframe= */ true, /* stopAtReadPosition= */ true);
        }
    }

    @Override
    public TrackOutput track(int id, int type) {
        synchronized (trackLock) {
            if (released) throw new IllegalStateException("MediaPeriod has been released");
            SampleQueue queue = queuesById.get(id);
            if (queue != null) {
                Integer previousType = trackTypesById.get(id);
                if (previousType != null && previousType != type) {
                    throw new IllegalStateException("Extractor changed track type for id " + id);
                }
                return queue;
            }

            queue = SampleQueue.createWithoutDrm(allocator);
            queue.setStartTimeUs(currentStartPositionUs);
            queue.setUpstreamFormatChangeListener(
                    format -> playbackHandler.post(this::maybeFinishPrepare));
            queuesById.put(id, queue);
            trackTypesById.put(id, type);
            sampleQueues.add(queue);
            return queue;
        }
    }

    @Override
    public void endTracks() {
        playbackHandler.post(() -> {
            if (released) return;
            tracksEnded = true;
            maybeFinishPrepare();
        });
    }

    @Override
    public void seekMap(SeekMap seekMap) {
        playbackHandler.post(() -> {
            if (released) return;
            this.seekMap = seekMap;
            seekMapListener.accept(seekMap);
            maybeFinishPrepare();
        });
    }

    @Override
    public void onLoadCompleted(
            VodMedia3Loadable loadable, long elapsedRealtimeMs, long loadDurationMs) {
        if (released) {
            releaseLoadable(loadable);
            return;
        }
        loadingFinished = true;
        releaseLoadable(loadable);
        maybeFinishPrepare();
        Callback currentCallback = callback;
        if (currentCallback != null) currentCallback.onContinueLoadingRequested(this);
    }

    @Override
    public void onLoadCanceled(
            VodMedia3Loadable loadable,
            long elapsedRealtimeMs,
            long loadDurationMs,
            boolean loaderReleased) {
        if (released || loaderReleased) return;
        releaseLoadable(loadable);
        if (pendingResetPositionUs != C.TIME_UNSET) {
            long resetPositionUs = pendingResetPositionUs;
            resetQueues(resetPositionUs);
            pendingResetPositionUs = C.TIME_UNSET;
            startLoading(resetPositionUs);
        } else {
            Callback currentCallback = callback;
            if (currentCallback != null) currentCallback.onContinueLoadingRequested(this);
        }
    }

    @Override
    public Loader.LoadErrorAction onLoadError(
            VodMedia3Loadable loadable,
            long elapsedRealtimeMs,
            long loadDurationMs,
            IOException error,
            int errorCount) {
        if (released || loadable.hasCleanupFailure()) return Loader.DONT_RETRY_FATAL;
        if (errorCount <= MIN_RETRY_COUNT) {
            return Loader.createRetryAction(
                    /* resetErrorCount= */ false, Math.min(1000L * errorCount, 5000L));
        }
        return Loader.DONT_RETRY_FATAL;
    }

    public void release() {
        if (released) return;
        released = true;
        callback = null;
        if (loader.isLoading()) {
            loader.release(() -> playbackHandler.post(this::releaseResources));
        } else {
            loader.release();
            releaseResources();
        }
    }

    private void startLoading(long positionUs) {
        if (released || loader.isLoading()) return;
        if (currentLoadable != null) releaseLoadable(currentLoadable);
        loader.clearFatalError();
        loadingFinished = false;
        currentStartPositionUs = positionUs;
        currentLoadable = new VodMedia3Loadable(
                readCoordinator, request, extractorsFactory, this, positionUs);
        loader.startLoading(currentLoadable, this, MIN_RETRY_COUNT);
    }

    private void resetQueues(long positionUs) {
        currentStartPositionUs = positionUs;
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            queue.reset(/* resetUpstreamFormat= */ true);
            queue.setStartTimeUs(positionUs);
        }
    }

    private void maybeFinishPrepare() {
        if (released || prepared || !tracksEnded || seekMap == null) return;

        List<TrackGroup> groups = new ArrayList<>();
        List<SampleQueue> queuesForGroups = new ArrayList<>();
        for (SampleQueue queue : sampleQueuesSnapshot()) {
            Format format = queue.getUpstreamFormat();
            if (format != null) {
                groups.add(new TrackGroup(format));
                queuesForGroups.add(queue);
            }
        }
        trackGroups = new TrackGroupArray(groups.toArray(new TrackGroup[0]));
        trackGroupQueues = queuesForGroups;
        prepared = true;

        Callback currentCallback = callback;
        if (currentCallback != null) currentCallback.onPrepared(this);
    }

    private List<SampleQueue> sampleQueuesSnapshot() {
        synchronized (trackLock) {
            return new ArrayList<>(sampleQueues);
        }
    }

    private void releaseLoadable(VodMedia3Loadable loadable) {
        if (currentLoadable == loadable) {
            request = loadable.currentRequest();
            currentLoadable = null;
        }
        loadable.release();
    }

    private void releaseResources() {
        if (currentLoadable != null) {
            currentLoadable.release();
            currentLoadable = null;
        }
        synchronized (trackLock) {
            for (SampleQueue queue : sampleQueues) queue.release();
            sampleQueues.clear();
            queuesById.clear();
            trackTypesById.clear();
        }
        trackGroupQueues.clear();
        trackGroups = TrackGroupArray.EMPTY;
    }

    private final class TrackSampleStream implements SampleStream {
        private final SampleQueue queue;

        TrackSampleStream(SampleQueue queue) {
            this.queue = queue;
        }

        @Override public boolean isReady() {
            return queue.isReady(loadingFinished);
        }

        @Override public void maybeThrowError() throws IOException {
            queue.maybeThrowError();
            loader.maybeThrowError();
        }

        @Override public int readData(
                FormatHolder formatHolder, DecoderInputBuffer buffer, int readFlags) {
            return queue.read(formatHolder, buffer, readFlags, loadingFinished);
        }

        @Override public int skipData(long positionUs) {
            int skipCount = queue.getSkipCount(positionUs, /* allowEndOfQueue= */ true);
            queue.skip(skipCount);
            return skipCount;
        }
    }
}
