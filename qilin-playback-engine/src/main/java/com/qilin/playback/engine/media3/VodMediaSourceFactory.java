package com.qilin.playback.engine.media3;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.ExtractorsFactory;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRequest;
import java.util.Objects;
import java9.util.function.Function;

/**
 * Factory for progressive VOD sources backed by Qilin's isolated read coordinator.
 *
 * <p>This first adapter supports progressive containers only. DRM, HLS, DASH and live sources are
 * intentionally not advertised by this factory.
 */
@UnstableApi
public final class VodMediaSourceFactory implements MediaSource.Factory {
    private final VodPlaybackReadCoordinator readCoordinator;
    private final ExtractorsFactory extractorsFactory;
    private final Function<MediaItem, VodRequest> requestResolver;

    public VodMediaSourceFactory(
            VodPlaybackReadCoordinator readCoordinator,
            ExtractorsFactory extractorsFactory,
            Function<MediaItem, VodRequest> requestResolver) {
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.extractorsFactory = Objects.requireNonNull(extractorsFactory, "extractorsFactory");
        this.requestResolver = Objects.requireNonNull(requestResolver, "requestResolver");
    }

    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(
            DrmSessionManagerProvider drmSessionManagerProvider) {
        // This progressive VOD adapter intentionally does not implement DRM.
        return this;
    }

    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(
            LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        // Retry policy is currently bounded and owned by VodMediaPeriod.
        return this;
    }

    @Override
    public int[] getSupportedTypes() {
        return new int[] { C.CONTENT_TYPE_OTHER };
    }

    @Override
    public MediaSource createMediaSource(MediaItem mediaItem) {
        Objects.requireNonNull(mediaItem, "mediaItem");
        VodRequest request = Objects.requireNonNull(
                requestResolver.apply(mediaItem), "requestResolver returned null");
        return new VodMediaSource(mediaItem, request, readCoordinator, extractorsFactory);
    }
}
