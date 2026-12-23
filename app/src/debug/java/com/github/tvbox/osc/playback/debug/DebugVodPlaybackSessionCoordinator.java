package com.github.tvbox.osc.playback.debug;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;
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
    private static final String TAG = "QilinVodSession";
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
    @Nullable private Activity boundActivity;
    @Nullable private Application lifecycleApplication;
    @Nullable private Application.ActivityLifecycleCallbacks lifecycleCallbacks;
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
            @NonNull Activity activity,
            @NonNull DebugVodControllerEventAdapter eventAdapter,
            @Nullable SurfaceHostFactory surfaceHostFactory,
            @Nullable Listener listener) {
        this(() -> new DebugVodPlaybackControlPort(activity),
                surfaceHostFactory, eventAdapter, listener);
        bindToActivity(activity);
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

    public void bindToActivity(@NonNull Activity activity) {
        if (activity == null) throw new NullPointerException("activity");
        if (boundActivity == activity) return;
        if (boundActivity != null) {
            throw new IllegalStateException("Coordinator is already bound to another Activity");
        }
        boundActivity = activity;
        lifecycleApplication = activity.getApplication();
        lifecycleCallbacks = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity candidate, Bundle state) { }
            @Override public void onActivityStarted(Activity candidate) { }
            @Override public void onActivityResumed(Activity candidate) {
                if (candidate == boundActivity) onHostResume();
            }
            @Override public void onActivityPaused(Activity candidate) {
                if (candidate == boundActivity) onHostPause();
            }
            @Override public void onActivityStopped(Activity candidate) { }
            @Override public void onActivitySaveInstanceState(Activity candidate, Bundle state) { }
            @Override public void onActivityDestroyed(Activity candidate) {
                if (candidate == boundActivity) release();
            }
        };
        lifecycleApplication.registerActivityLifecycleCallbacks(lifecycleCallbacks);
    }

    private void unbindFromActivity() {
        Application app = lifecycleApplication;
        Application.ActivityLifecycleCallbacks callbacks = lifecycleCallbacks;
        lifecycleApplication = null;
        lifecycleCallbacks = null;
        boundActivity = null;
        if (app != null && callbacks != null) app.unregisterActivityLifecycleCallbacks(callbacks);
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
        unbindFromActivity();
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
            logError("SESSION_CREATE_FAILED session_id=" + sessionId, failure);
            if (current != null) current.onSessionCreationFailed(sessionId, failure);
            return;
        }

        activeSessionId = sessionId;
        activePort = created;
        releaseRequested = false;
        final long callbackSessionId = sessionId;
        final PlaybackControlPort callbackPort = created;
        PlaybackControlPort.Listener coordinatorListener = new PlaybackControlPort.Listener() {
            @Override
            public void onSnapshotChanged(@NonNull PlaybackSnapshot snapshot) {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    if (snapshot.state() == PlaybackSnapshot.State.ERROR
                            || snapshot.state() == PlaybackSnapshot.State.READY) {
                        logInfo("SESSION_STATE id=" + callbackSessionId
                                + " state=" + snapshot.state()
                                + " position_ms=" + snapshot.positionMs()
                                + " buffered_ms=" + snapshot.bufferedPositionMs());
                    }
                    eventAdapter.onSnapshotChanged(callbackSessionId, snapshot);
                }
            }

            @Override
            public void onFirstFrameRendered() {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    logInfo("FIRST_FRAME_RENDERED session_id=" + callbackSessionId);
                    eventAdapter.onFirstFrameRendered(
                            callbackSessionId, callbackPort.snapshot());
                }
            }

            @Override
            public void onError(int errorCode, @Nullable String errorCodeName,
                                @Nullable String safeMessage) {
                if (isCurrent(callbackSessionId, callbackPort)) {
                    logWarn("ENGINE_ERROR session_id=" + callbackSessionId
                            + " code=" + errorCode
                            + " code_name=" + (errorCodeName == null ? "unknown" : errorCodeName)
                            + " detail=" + (safeMessage == null ? "unknown" : safeMessage));
                    eventAdapter.onError(callbackSessionId, callbackPort.snapshot());
                }
            }

            @Override
            public void onReleased() {
                handleReleased(callbackSessionId, callbackPort);
            }
        };
        if (created instanceof DebugVodPlaybackControlPort) {
            ((DebugVodPlaybackControlPort) created).addListener(coordinatorListener);
        } else {
            created.setListener(coordinatorListener);
        }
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

    private static void logInfo(String message) {
        try {
            Log.i(TAG, message);
        } catch (RuntimeException ignored) {
            // Android Log is unavailable in the local JVM unit-test environment.
        }
    }

    private static void logWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (RuntimeException ignored) {
            // Android Log is unavailable in the local JVM unit-test environment.
        }
    }

    private static void logError(String message, Throwable failure) {
        try {
            Log.e(TAG, message, failure);
        } catch (RuntimeException ignored) {
            // Android Log is unavailable in the local JVM unit-test environment.
        }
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
