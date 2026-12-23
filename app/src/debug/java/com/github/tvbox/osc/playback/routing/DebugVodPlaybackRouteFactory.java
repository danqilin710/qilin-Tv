package com.github.tvbox.osc.playback.routing;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.playback.contract.PlaybackRequest;

import java.net.URI;
import java.util.Map;

/**
 * Debug-only admission and dispatch boundary for the Media3 VOD engine.
 *
 * Classification happens before the session factory is invoked. Rejected or
 * ambiguous media therefore cannot allocate a Debug port or Media3 player.
 * Callers are expected to use this on the playback host's main thread.
 */
public final class DebugVodPlaybackRouteFactory {
    public interface EngineSession {
        void prepare(@NonNull PlaybackRequest request);
    }

    public interface EngineSessionFactory {
        @NonNull EngineSession create();
    }

    public static final class RouteResult {
        private final boolean accepted;
        @NonNull private final VodPlaybackClassifier.Reason reason;
        @Nullable private final PlaybackRequest request;
        private final boolean dispatched;
        @Nullable private final RuntimeException failure;

        private RouteResult(
                boolean accepted,
                @NonNull VodPlaybackClassifier.Reason reason,
                @Nullable PlaybackRequest request,
                boolean dispatched,
                @Nullable RuntimeException failure) {
            this.accepted = accepted;
            this.reason = reason;
            this.request = request;
            this.dispatched = dispatched;
            this.failure = failure;
        }

        public boolean isAccepted() { return accepted; }
        @NonNull public VodPlaybackClassifier.Reason reason() { return reason; }
        @Nullable public PlaybackRequest request() { return request; }
        public boolean isDispatched() { return dispatched; }
        @Nullable public RuntimeException failure() { return failure; }
    }

    @NonNull private final EngineSessionFactory sessionFactory;
    @Nullable private EngineSession session;

    public DebugVodPlaybackRouteFactory(@NonNull EngineSessionFactory sessionFactory) {
        if (sessionFactory == null) throw new NullPointerException("sessionFactory");
        this.sessionFactory = sessionFactory;
    }

    /**
     * Routes positively classified progressive containers, HLS VOD or DASH VOD media to the Debug engine.
     * All other media remains the caller's responsibility (the legacy Doikki path).
     */
    @NonNull
    public RouteResult route(
            @Nullable String uriText,
            @Nullable String contentType,
            @NonNull String contentId,
            @NonNull String sourceId,
            @NonNull String variantId,
            @Nullable Map<String, String> headers) {
        VodPlaybackClassifier.Result classification =
                VodPlaybackClassifier.classify(uriText, contentType);
        if (!classification.isAccepted()) {
            return new RouteResult(false, classification.reason(), null, false, null);
        }

        final PlaybackRequest request;
        try {
            URI uri = URI.create(uriText.trim());
            PlaybackRequest.Builder builder;
            switch (classification.format()) {
                case HLS:
                    builder = PlaybackRequest.hlsVod(uri, contentId, sourceId, variantId);
                    break;
                case DASH:
                    builder = PlaybackRequest.dashVod(uri, contentId, sourceId, variantId);
                    break;
                case PROGRESSIVE:
                    builder = PlaybackRequest.progressiveContainerVod(
                            uri, contentId, sourceId, variantId);
                    break;
                case MP4:
                default:
                    builder = PlaybackRequest.progressiveVod(uri, contentId, sourceId, variantId);
                    break;
            }
            if (headers != null) builder.headers(headers);
            request = builder.build();
        } catch (RuntimeException invalidRequest) {
            // A classifier admission must never turn malformed metadata into engine creation.
            return new RouteResult(true,
                    classification.reason(), null, false, invalidRequest);
        }

        try {
            if (session == null) {
                session = sessionFactory.create();
                if (session == null) throw new IllegalStateException("EngineSessionFactory returned null");
            }
            session.prepare(request);
            return new RouteResult(true, classification.reason(), request, true, null);
        } catch (RuntimeException failure) {
            return new RouteResult(true, classification.reason(), request, false, failure);
        }
    }
}
