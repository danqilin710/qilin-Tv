package com.github.tvbox.osc.playback.debug;

import android.content.Context;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.controller.DebugVodControllerEventAdapter;

/**
 * Debug-only owner of one PlaybackControlPort session at a time.
 *
 * A replacement is created only from the matching port's onReleased callback,
 * which the Media3 adapter emits after player, read-coordinator and cache cleanup.
 * All methods and callbacks are main-thread confined.
 */
public final class DebugVodPlaybackSessionCoordinator {
    public interface PortFactory {
        @NonNull PlaybackControlPort create();
    }

    public interface Listener {
        void onSessionCreated(long sessionId, @NonNull PlaybackControlPort port);
        void onSessionCreationFailed(long sessionId, @NonNull Throwable failure);
    }

    public interface SurfaceHost {
        void onHostPause();
        void onHostResume();
        void dispose();
    }

    public interface SurfaceHostFactory {
        @NonNull SurfaceHost create(@NonNull PlaybackControlPort port);
    }

    private final PortFactory factory;
    @Nullable private final SurfaceHostFactory surfaceHostFactory;
    private final DebugVodControllerEventAdapter eventAdapter;
    @Nullable private SurfaceHost activeSurfaceHost;
    @Nullable private Listener listener;
    @Nullable private PlaybackControlPort activePort;
    private long activeSessionId;
    private boolean replacementPending;
    private boolean terminalRelease;
    private boolean releaseRequested;

    /** Convenience constructor wired to the real DebugVodPlaybackControlPort. */
    public DebugVodPlaybackSessionCoordinator(
            @NonNull Context context,
            @NonNull DebugVodControllerEventAdapter eventAdapter,
            @Nullable Listener listener) {
        this(() -> new DebugVodPlaybackControlPort(context), null, eventAdapter, listener);
    }

    public DebugVodPlaybackSessionCoordinator(
            @NonNull PortFactory factory,
            @NonNull DebugVodControllerEventAdapter eventAdapter,
            @Nullable Listener listener) {
        this(factory, null, eventAdapter, listener);
    }

    public DebugVodPlaybackSessionCoordinator(
            @NonNull PortFactory factory,
            @Nullable SurfaceHostFactory surfaceHostFactory,
            @NonNull DebugVodControllerEventAdapter eventAdapter,
            @Nullable Listener listener) {
        this.factory = factory;
        this.surfaceHostFactory = surfaceHostFactory;
        this.eventAdapter = eventAdapter;
        this.listener = listener;
    }

    public void onHostPause() {
        SurfaceHost host = activeSurfaceHost;
        if (host != null && !releaseRequested) host.onHostPause();
    }

    public void onHostResume() {
        SurfaceHost host = activeSurfaceHost;
        if (host != null && !releaseRequested) host.onHostResume();
    }

    /** Creates the first port. Subsequent calls request an orderly replacement. */
    public void startOrReplace() {
        if (terminalRelease) throw new IllegalStateException("Coordinator is terminally released");
        if (activePort == null) {
            // If creation previously failed, retry the already-open session token.
            createPort(eventAdapter.currentSessionId());
            return;
        }
        replacementPending = true;
        requestActiveRelease();
    }

    /** Permanently releases the current port and suppresses pending replacement. */
    public void release() {
        terminalRelease = true;
        replacementPending = false;
        if (activePort != null) requestActiveRelease();
    }

    @Nullable
    public PlaybackControlPort currentPort() {
        return activePort;
    }

    public long currentSessionId() {
        return activeSessionId;
    }

    public boolean isReleasePending() {
        return releaseRequested;
    }

    private void createPort(long sessionId) {
        PlaybackControlPort created;
        try {
            created = factory.create();
            if (created == null) throw new IllegalStateException("PortFactory returned null");
        } catch (Throwable failure) {
            activePort = null;
            activeSessionId = sessionId;
            Listener current = listener;
            if (current != null) current.onSessionCreationFailed(sessionId, failure);
            return;
        }

        activeSessionId = sessionId;
        activePort = created;
        releaseRequested = false;
        final long callbackSessionId = sessionId;
        final PlaybackControlPort callbackPort = created;
        created.setListener(new PlaybackControlPort.Listener() {
            @Override
            public void onSnapshotChanged(@NonNull PlaybackSnapshot snapshot) {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    eventAdapter.onSnapshotChanged(callbackSessionId, snapshot);
                }
            }

            @Override
            public void onFirstFrameRendered() {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    eventAdapter.onFirstFrameRendered(
                            callbackSessionId, callbackPort.snapshot());
                }
            }

            @Override
            public void onError(int errorCode, @Nullable String errorCodeName,
                                @Nullable String safeMessage) {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    eventAdapter.onError(callbackSessionId, callbackPort.snapshot());
                }
            }

            @Override
            public void onReleased() {
                handleReleased(callbackSessionId, callbackPort);
            }
        });
        if (surfaceHostFactory != null) {
            try {
                activeSurfaceHost = surfaceHostFactory.create(created);
                if (activeSurfaceHost == null) {
                    throw new IllegalStateException("SurfaceHostFactory returned null");
                }
            } catch (Throwable failure) {
                activeSurfaceHost = null;
                Listener current = listener;
                if (current != null) current.onSessionCreationFailed(sessionId, failure);
                requestActiveRelease();
                return;
            }
        }

        Listener current = listener;
        if (current != null) current.onSessionCreated(sessionId, created);
    }

    private boolean isCurrent(long sessionId, PlaybackControlPort port) {
        return activeSessionId == sessionId && activePort == port && !releaseRequested;
    }

    private void requestActiveRelease() {
        if (activePort == null || releaseRequested) return;
        long releasingSessionId = activeSessionId;
        PlaybackControlPort releasingPort = activePort;
        if (!eventAdapter.onSessionReleaseStarted(releasingSessionId)) {
            throw new IllegalStateException("Unable to close active playback session");
        }
        releaseRequested = true;
        SurfaceHost host = activeSurfaceHost;
        activeSurfaceHost = null;
        if (host != null) {
            try {
                host.dispose();
            } catch (Throwable failure) {
                Listener current = listener;
                if (current != null) current.onSessionCreationFailed(releasingSessionId, failure);
                // Engine release still runs; Media3 clears its output before player.release().
            }
        }
        try {
            releasingPort.release();
        } catch (Throwable failure) {
            // Do not open another port: release completion was not acknowledged.
            Listener current = listener;
            if (current != null) current.onSessionCreationFailed(releasingSessionId, failure);
        }
    }

    private void handleReleased(long sessionId, PlaybackControlPort port) {
        if (activeSessionId != sessionId || activePort != port || !releaseRequested) return;
        if (!eventAdapter.onSessionReleased(sessionId)) return;

        activePort = null;
        activeSurfaceHost = null;
        releaseRequested = false;
        if (replacementPending && !terminalRelease) {
            replacementPending = false;
            createPort(eventAdapter.beginNewSession());
        }
    }
}
