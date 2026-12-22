package com.qilin.playback.engine.media3;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.source.BaseMediaSource;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;
import androidx.media3.exoplayer.upstream.Allocator;
import androidx.media3.datasource.TransferListener;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.SeekMap;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRequest;
import java.util.Objects;

/** One-window, one-period progressive VOD MediaSource. DRM, HLS and DASH are out of scope. */
@UnstableApi
public final class VodMediaSource extends BaseMediaSource {
    private final MediaItem mediaItem;
    private final VodRequest request;
    private final VodPlaybackReadCoordinator readCoordinator;
    private final ExtractorsFactory extractorsFactory;

    VodMediaSource(
            MediaItem mediaItem,
            VodRequest request,
            VodPlaybackReadCoordinator readCoordinator,
            ExtractorsFactory extractorsFactory) {
        this.mediaItem = Objects.requireNonNull(mediaItem, "mediaItem");
        this.request = Objects.requireNonNull(request, "request");
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.extractorsFactory = Objects.requireNonNull(extractorsFactory, "extractorsFactory");
    }

    @Override
    protected void prepareSourceInternal(TransferListener mediaTransferListener) {
        refreshSourceInfo(new SinglePeriodTimeline(
                C.TIME_UNSET, /* isSeekable= */ false, /* isDynamic= */ false,
                /* useLiveConfiguration= */ false, /* manifest= */ null, mediaItem));
    }

    @Override
    protected void releaseSourceInternal() { }

    @Override
    public MediaItem getMediaItem() {
        return mediaItem;
    }

    @Override
    public void maybeThrowSourceInfoRefreshError() { }

    @Override
    public MediaPeriod createPeriod(MediaPeriodId id, Allocator allocator, long startPositionUs) {
        if (id.isAd()) throw new IllegalArgumentException("Progressive VOD source does not support ads");
        return new VodMediaPeriod(
                readCoordinator, request, extractorsFactory, allocator, startPositionUs,
                this::onSeekMapUpdated);
    }

    @Override
    public void releasePeriod(MediaPeriod mediaPeriod) {
        if (!(mediaPeriod instanceof VodMediaPeriod)) {
            throw new IllegalArgumentException("MediaPeriod was not created by this source");
        }
        ((VodMediaPeriod) mediaPeriod).release();
    }

    private void onSeekMapUpdated(SeekMap seekMap) {
        refreshSourceInfo(new SinglePeriodTimeline(
                seekMap.getDurationUs(), seekMap.isSeekable(), /* isDynamic= */ false,
                /* useLiveConfiguration= */ false, /* manifest= */ null, mediaItem));
    }
}
