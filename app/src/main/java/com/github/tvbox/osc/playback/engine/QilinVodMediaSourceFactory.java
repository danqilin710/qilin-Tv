package com.github.tvbox.osc.playback.engine;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.ExtractorsFactory;

import com.github.tvbox.osc.playback.buffer.BufferUpstreamDataSourceFactory;
import com.qilin.playback.engine.media3.VodMediaSourceFactory;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.TaskCallScope;

import java.util.Objects;

import okhttp3.Call;
import java9.util.function.Function;

/** Dispatches MP4 progressive, HLS and DASH VOD to isolated, format-appropriate Media3 sources. */
@UnstableApi
final class QilinVodMediaSourceFactory implements MediaSource.Factory {
    private final VodMediaSourceFactory progressiveFactory;
    private final BufferUpstreamDataSourceFactory bufferUpstreamFactory;
    private final Function<MediaItem, VodRequest> requestResolver;
    private final CallScopeProvider callScopeProvider;
    private final Call.Factory callFactory;
    @Nullable private DrmSessionManagerProvider drmProvider;
    @Nullable private LoadErrorHandlingPolicy loadErrorHandlingPolicy;

    QilinVodMediaSourceFactory(
            VodPlaybackReadCoordinator readCoordinator,
            BufferUpstreamDataSourceFactory bufferUpstreamFactory,
            ExtractorsFactory extractorsFactory,
            Function<MediaItem, VodRequest> requestResolver,
            CallScopeProvider callScopeProvider,
            Call.Factory callFactory) {
        this.progressiveFactory = new VodMediaSourceFactory(
                Objects.requireNonNull(readCoordinator, "readCoordinator"),
                Objects.requireNonNull(extractorsFactory, "extractorsFactory"),
                Objects.requireNonNull(requestResolver, "requestResolver"));
        this.bufferUpstreamFactory = Objects.requireNonNull(
                bufferUpstreamFactory, "bufferUpstreamFactory");
        this.requestResolver = requestResolver;
        this.callScopeProvider = Objects.requireNonNull(callScopeProvider, "callScopeProvider");
        this.callFactory = Objects.requireNonNull(callFactory, "callFactory");
    }

    interface CallScopeProvider {
        TaskCallScope current();
    }

    private AdaptiveBufferDataSourceFactory adaptiveFactory(MediaItem mediaItem) {
        TaskCallScope scope = callScopeProvider.current();
        if (scope == null) throw new IllegalStateException("Adaptive VOD call scope is unavailable");
        return new AdaptiveBufferDataSourceFactory(
                bufferUpstreamFactory, requestResolver.apply(mediaItem), scope, callFactory);
    }

    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(
            DrmSessionManagerProvider drmSessionManagerProvider) {
        drmProvider = drmSessionManagerProvider;
        progressiveFactory.setDrmSessionManagerProvider(drmSessionManagerProvider);
        return this;
    }

    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(
            LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy;
        progressiveFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
        return this;
    }

    @Override
    public int[] getSupportedTypes() {
        return new int[] { C.CONTENT_TYPE_OTHER, C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_DASH };
    }

    @Override
    public MediaSource createMediaSource(MediaItem mediaItem) {
        Objects.requireNonNull(mediaItem, "mediaItem");
        String mimeType = mediaItem.localConfiguration == null
                ? null : mediaItem.localConfiguration.mimeType;
        if (MimeTypes.APPLICATION_M3U8.equals(mimeType)) {
            HlsMediaSource.Factory factory = new HlsMediaSource.Factory(adaptiveFactory(mediaItem));
            if (drmProvider != null) factory.setDrmSessionManagerProvider(drmProvider);
            if (loadErrorHandlingPolicy != null) {
                factory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
            }
            return factory.createMediaSource(mediaItem);
        }
        if (MimeTypes.APPLICATION_MPD.equals(mimeType)) {
            DashMediaSource.Factory factory = new DashMediaSource.Factory(adaptiveFactory(mediaItem));
            if (drmProvider != null) factory.setDrmSessionManagerProvider(drmProvider);
            if (loadErrorHandlingPolicy != null) {
                factory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
            }
            return factory.createMediaSource(mediaItem);
        }
        return progressiveFactory.createMediaSource(mediaItem);
    }
}
