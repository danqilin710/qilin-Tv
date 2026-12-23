package com.github.tvbox.osc.playback.integration;

import android.app.Activity;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.controller.DebugVodControllerEventAdapter;
import com.github.tvbox.osc.playback.debug.DebugVodPlaybackSessionCoordinator;
import com.github.tvbox.osc.playback.debug.DebugVodSurfaceHost;
import com.github.tvbox.osc.playback.routing.DebugVodPlaybackRouteFactory;
import com.github.tvbox.osc.playback.routing.VodPlaybackClassifier;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.util.PlaybackRequestFingerprint;

import com.github.tvbox.osc.player.controller.DebugEngineVodPlaybackControl;

import java.net.URI;
import java.util.HashMap;

/** Debug-only VOD bridge. Doikki remains paused and available until fallback is no longer needed. */
public final class VodPlaybackBuildIntegration {
    private static final String TAG = "QilinVodIntegration";

    public interface Callback {
        void onFirstFrame();
        void onCompleted();
        void onFallback(long positionMs, String reason);
    }

    @Nullable private DebugVodPlaybackSessionCoordinator coordinator;
    @Nullable private DebugVodPlaybackRouteFactory routeFactory;
    @Nullable private DebugEngineVodPlaybackControl control;
    @Nullable private DebugVodControllerEventAdapter eventAdapter;
    @Nullable private Callback callback;
    @Nullable private MyVideoView legacyVideoView;
    private long requestedStartPositionMs;
    private boolean fallbackDelivered;

    public boolean tryStart(
            @NonNull Activity activity,
            @NonNull MyVideoView videoView,
            @NonNull VodController controller,
            @NonNull String url,
            @Nullable HashMap<String, String> headers,
            @NonNull String contentId,
            @NonNull String sourceId,
            @NonNull String variantId,
            long startPositionMs,
            @NonNull Callback callback) {
        String contentType = resolveLocalManifestContentType(url);
        VodPlaybackClassifier.Result admission = VodPlaybackClassifier.classify(url, contentType);
        if (!admission.isAccepted()) {
            release();
            return false;
        }

        this.callback = callback;
        this.legacyVideoView = videoView;
        requestedStartPositionMs = Math.max(0L, startPositionMs);
        fallbackDelivered = false;
        Log.i(TAG, "REQUEST_FINGERPRINT stage=HOST_ENTRY"
                + " url_fp=" + PlaybackRequestFingerprint.url(url)
                + " headers_fp=" + PlaybackRequestFingerprint.headers(headers)
                + " identity_fp=" + PlaybackRequestFingerprint.identity(
                        contentId, sourceId, variantId));

        if (coordinator == null) {
            videoView.pause();
            videoView.pauseDanmakuForEngine();
            videoView.hideLegacyRenderViewForEngine();
            createSession(activity, videoView, controller);
            routeFactory = new DebugVodPlaybackRouteFactory(() -> request -> {
                PlaybackControlPort active = coordinator == null ? null : coordinator.currentPort();
                if (active == null || control == null) {
                    throw new IllegalStateException("Debug Media3 session is unavailable");
                }
                control.prepare(request);
                if (requestedStartPositionMs > 0L) active.seekTo(requestedStartPositionMs);
                control.start();
            });
        }

        if (coordinator != null && control != null) {
            // PlayFragment may release the legacy Doikki view between episodes.
            // Reassert Media3 ownership before every item so the blank legacy
            // render target cannot cover the active engine TextureView.
            videoView.hideLegacyRenderViewForEngine();
            videoView.pauseDanmakuForEngine();
        }
        if (eventAdapter != null) eventAdapter.onNewItem();
        DebugVodPlaybackRouteFactory.RouteResult result = routeFactory.route(
                url, contentType, contentId, sourceId, variantId, headers);
        if (!result.isAccepted()) {
            release();
            return false;
        }
        if (!result.isDispatched()) {
            deliverFallback(requestedStartPositionMs,
                    result.failure() == null ? "DISPATCH_FAILED"
                            : result.failure().getClass().getSimpleName());
        }
        return true;
    }

    /**
     * Preserve MIME evidence for Qilin's own tokenized manifest endpoints.
     * Their URLs intentionally have no media extension, so dropping the known
     * local response MIME would incorrectly route purified HLS back to Doikki.
     * Only the exact loopback server/port owned by RemoteServer is trusted.
     */
    @Nullable
    static String resolveLocalManifestContentType(@NonNull String url) {
        try {
            URI uri = URI.create(url);
            if (!"http".equalsIgnoreCase(uri.getScheme())
                    || !"127.0.0.1".equals(uri.getHost())
                    || uri.getPort() != RemoteServer.serverPort) {
                return null;
            }
            String path = uri.getPath();
            if ("/m3u8".equals(path)) return "application/vnd.apple.mpegurl";
            if (path != null && path.startsWith("/dash/")) return "application/dash+xml";
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        return null;
    }

    private void createSession(
            Activity activity, MyVideoView videoView, VodController controller) {
        DebugVodControllerEventAdapter adapter = new DebugVodControllerEventAdapter(
                new DebugVodControllerEventAdapter.Listener() {
                    @Override public void onStateChanged(int state) { }
                    @Override public void prepared() { }
                    @Override public void playStarted() {
                        Callback current = VodPlaybackBuildIntegration.this.callback;
                        if (current != null && !fallbackDelivered) current.onFirstFrame();
                    }
                    @Override public void playNext(boolean removeProgress) {
                        Callback current = VodPlaybackBuildIntegration.this.callback;
                        if (current != null && !fallbackDelivered) current.onCompleted();
                    }
                    @Override public void errReplay() {
                        PlaybackSnapshot snapshot = currentSnapshot();
                        long position = snapshot == null
                                ? requestedStartPositionMs : snapshot.positionMs();
                        deliverFallback(position, "ENGINE_ERROR");
                    }
                });
        this.eventAdapter = adapter;

        coordinator = new DebugVodPlaybackSessionCoordinator(
                activity,
                adapter,
                port -> new DebugVodSurfaceHost(videoView, port,
                        new DebugVodSurfaceHost.Listener() {
                            @Override public void onSurfaceAttached() {
                                Log.i(TAG, "MEDIA3_SURFACE_ATTACHED");
                            }
                            @Override public void onSurfaceAttachFailed(RuntimeException failure) {
                                deliverFallback(requestedStartPositionMs,
                                        "SURFACE_" + failure.getClass().getSimpleName());
                            }
                        }),
                new DebugVodPlaybackSessionCoordinator.Listener() {
                    @Override public void onSessionCreated(long sessionId, PlaybackControlPort port) {
                        control = new DebugEngineVodPlaybackControl(controller, port, videoView, false);
                        Log.i(TAG, "MEDIA3_SESSION_CREATED id=" + sessionId);
                    }
                    @Override public void onSessionCreationFailed(long sessionId, Throwable failure) {
                        deliverFallback(requestedStartPositionMs,
                                "SESSION_" + failure.getClass().getSimpleName());
                    }
                });
        coordinator.startOrReplace();
    }

    @Nullable
    private PlaybackSnapshot currentSnapshot() {
        try {
            PlaybackControlPort port = coordinator == null ? null : coordinator.currentPort();
            return port == null ? null : port.snapshot();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private void deliverFallback(long positionMs, String reason) {
        if (fallbackDelivered) return;
        fallbackDelivered = true;
        Callback current = callback;
        DebugVodPlaybackSessionCoordinator oldCoordinator = coordinator;
        coordinator = null;
        routeFactory = null;
        control = null;
        eventAdapter = null;
        if (oldCoordinator != null) {
            try {
                oldCoordinator.release();
            } catch (RuntimeException failure) {
                Log.e(TAG, "Media3 release during fallback failed", failure);
            }
        }
        MyVideoView legacy = legacyVideoView;
        if (legacy != null) legacy.restoreLegacyRenderViewAfterEngine();
        legacyVideoView = null;
        Log.w(TAG, "FALLBACK_TO_DOIKKI reason=" + reason
                + " positionMs=" + Math.max(0L, positionMs));
        if (current != null) current.onFallback(Math.max(0L, positionMs), reason);
    }

    public boolean isEngineActive() { return coordinator != null && control != null; }

    public long currentPositionMs() {
        PlaybackSnapshot snapshot = currentSnapshot();
        return snapshot == null ? -1L : snapshot.positionMs();
    }

    public boolean onHostPause() {
        if (coordinator == null) return false;
        coordinator.onHostPause();
        return true;
    }

    public boolean onHostResume() {
        if (coordinator == null) return false;
        coordinator.onHostResume();
        return true;
    }

    public boolean onStartWatchdog() {
        if (coordinator == null || fallbackDelivered) return false;
        PlaybackSnapshot snapshot = currentSnapshot();
        long position = snapshot == null
                ? requestedStartPositionMs : snapshot.positionMs();
        deliverFallback(position, "START_WATCHDOG");
        return true;
    }

    public void release() {
        DebugVodPlaybackSessionCoordinator oldCoordinator = coordinator;
        coordinator = null;
        routeFactory = null;
        control = null;
        eventAdapter = null;
        callback = null;
        fallbackDelivered = true;
        MyVideoView legacy = legacyVideoView;
        legacyVideoView = null;
        if (oldCoordinator != null) oldCoordinator.release();
        if (legacy != null) legacy.restoreLegacyRenderViewAfterEngine();
    }
}
