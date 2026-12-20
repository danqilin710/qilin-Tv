package com.github.tvbox.osc.playback.controller;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.contract.PlaybackStateMapper;

/**
 * Debug-only bridge from engine events to VOD business callbacks.
 *
 * This adapter deliberately does not call VodController.setPlayState() or
 * BaseVideoController callbacks. A host may render the mapped state through
 * its own debug UI without entering the legacy Doikki component lifecycle.
 *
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

    public DebugVodControllerEventAdapter(@NonNull Listener listener) {
        this(listener, new PlaybackStateMapper());
    }

    DebugVodControllerEventAdapter(@NonNull Listener listener,
                                   @NonNull PlaybackStateMapper stateMapper) {
        this.listener = listener;
        this.stateMapper = stateMapper;
        this.stateMapper.resetForNewItem();
    }

    /** Starts a fresh one-shot event cycle for a newly selected item. */
    public void resetForNewItem() {
        stateMapper.resetForNewItem();
    }

    /** Handles ordinary engine state changes, including repeated READY/ENDED/ERROR. */
    public void onSnapshotChanged(@NonNull PlaybackSnapshot snapshot) {
        dispatch(stateMapper.map(snapshot));
    }

    /** Must be called only from the engine's rendered-first-frame callback. */
    public void onFirstFrameRendered(@NonNull PlaybackSnapshot snapshot) {
        dispatch(stateMapper.onFirstFrame(snapshot));
    }

    /** Shares the mapper's ERROR gate with a later ERROR snapshot. */
    public void onError(@NonNull PlaybackSnapshot snapshot) {
        dispatch(stateMapper.onError(snapshot));
    }

    private void dispatch(@NonNull PlaybackStateMapper.Transition transition) {
        listener.onStateChanged(transition.legacyState());
        if (transition.shouldDispatchPrepared()) {
            listener.prepared();
        }
        if (transition.shouldDispatchFirstFrame()) {
            listener.playStarted();
        }
        if (transition.shouldDispatchError()) {
            listener.errReplay();
        }
        if (transition.shouldDispatchCompleted()) {
            listener.playNext(true);
        }
    }
}
