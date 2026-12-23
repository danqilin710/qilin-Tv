package com.github.tvbox.osc.playback.controller;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.contract.PlaybackStateMapper;

/**
 * Debug-only bridge from engine events to VOD business callbacks.
 *
 * It never calls VodController.setPlayState() or BaseVideoController callbacks.
 * All methods are expected to be called on the playback host's main thread.
 */
public final class DebugVodControllerEventAdapter {
    public interface Listener {
        /** Receives the mapped legacy state for debug UI only. */
        void onStateChanged(int legacyState);
        void prepared();
        /** Dispatched once after the engine reports its actual first frame. */
        void playStarted();
        void playNext(boolean removeProgress);
        void errReplay();
    }

    private final PlaybackStateMapper stateMapper;
    private final Listener listener;
    private long currentSessionId = 1L;
    private boolean releaseStarted;
    private boolean releaseCompleted;

    public DebugVodControllerEventAdapter(@NonNull Listener listener) {
        this(listener, new PlaybackStateMapper());
    }

    DebugVodControllerEventAdapter(@NonNull Listener listener,
                                   @NonNull PlaybackStateMapper stateMapper) {
        this.listener = listener;
        this.stateMapper = stateMapper;
        this.stateMapper.resetForNewItem();
    }

    /** The token that must accompany every callback from the active engine session. */
    public long currentSessionId() {
        return currentSessionId;
    }

    /** Reset one-shot playback events when the same engine session accepts a new media item. */
    public void onNewItem() {
        if (releaseStarted || releaseCompleted) {
            throw new IllegalStateException("Cannot begin a media item while the session is releasing");
        }
        stateMapper.resetForNewItem();
    }

    /**
     * Closes the current session to further callbacks before requesting engine release.
     * A new session cannot begin until onSessionReleased acknowledges completion.
     */
    public boolean onSessionReleaseStarted(long sessionId) {
        if (sessionId != currentSessionId || releaseStarted) return false;
        releaseStarted = true;
        releaseCompleted = false;
        return true;
    }

    /** Must be called only from the matching engine release-completion callback. */
    public boolean onSessionReleased(long sessionId) {
        if (sessionId != currentSessionId || !releaseStarted || releaseCompleted) {
            return false;
        }
        releaseCompleted = true;
        return true;
    }

    /**
     * Opens the next session only after the previous engine has confirmed release.
     * Returns its monotonically increasing ID.
     */
    public long beginNewSession() {
        if (currentSessionId != 0L && (!releaseStarted || !releaseCompleted)) {
            throw new IllegalStateException(
                    "Previous playback session must finish release before switching");
        }
        currentSessionId++;
        releaseStarted = false;
        releaseCompleted = false;
        stateMapper.resetForNewItem();
        return currentSessionId;
    }

    public void onSnapshotChanged(long sessionId, @NonNull PlaybackSnapshot snapshot) {
        if (!accepts(sessionId)) return;
        dispatch(stateMapper.map(snapshot));
    }

    /** Must be called only from the engine's rendered-first-frame callback. */
    public void onFirstFrameRendered(long sessionId, @NonNull PlaybackSnapshot snapshot) {
        if (!accepts(sessionId)) return;
        dispatch(stateMapper.onFirstFrame(snapshot));
    }

    /** Shares the mapper's ERROR gate with a later ERROR snapshot. */
    public void onError(long sessionId, @NonNull PlaybackSnapshot snapshot) {
        if (!accepts(sessionId)) return;
        dispatch(stateMapper.onError(snapshot));
    }

    private boolean accepts(long sessionId) {
        return sessionId == currentSessionId && !releaseStarted;
    }

    private void dispatch(@NonNull PlaybackStateMapper.Transition transition) {
        listener.onStateChanged(transition.legacyState());
        if (transition.shouldDispatchPrepared()) listener.prepared();
        if (transition.shouldDispatchFirstFrame()) listener.playStarted();
        if (transition.shouldDispatchError()) listener.errReplay();
        if (transition.shouldDispatchCompleted()) listener.playNext(true);
    }
}
