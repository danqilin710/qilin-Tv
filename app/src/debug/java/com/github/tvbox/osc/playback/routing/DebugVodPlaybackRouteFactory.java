package com.github.tvbox.osc.playback.routing;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.playback.contract.PlaybackRequest;

import java.net.URI;
import java.util.Collections;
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
        @NonNull private final Mp4PlaybackClassifier.Reason reason;
        @Nullable private final PlaybackRequest request;
        private final boolean dispatched;
        @Nullable private final RuntimeException failure;

        private RouteResult(
                boolean accepted,
                @NonNull Mp4PlaybackClassifier.Reason reason,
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
        @NonNull public Mp4PlaybackClassifier.Reason reason() { return reason; }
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
     * Routes only positively classified MP4 media to the Debug engine.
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
        Mp4PlaybackClassifier.Result classification =
                Mp4PlaybackClassifier.classify(uriText, contentType);
        if (!classification.isAccepted()) {
            return new RouteResult(false, classification.reason(), null, false, null);
        }

        final PlaybackRequest request;
        try {
            PlaybackRequest.Builder builder = PlaybackRequest.progressiveVod(
                    URI.create(uriText.trim()), contentId, sourceId, variantId);
            if (headers != null) builder.headers(headers);
            request = builder.build();
        } catch (RuntimeException invalidRequest) {
            // A classifier admission must never turn malformed metadata into engine creation.
            return new RouteResult(false,
                    Mp4PlaybackClassifier.Reason.REJECTED_INVALID_URI,
                    null, false, invalidRequest);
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
