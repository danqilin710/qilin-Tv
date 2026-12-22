package com.github.tvbox.osc.playback.contract;

import androidx.annotation.NonNull;

import xyz.doikki.videoplayer.player.VideoView;

/** Maps engine snapshots to legacy controller states with per-item event gates. */
public final class PlaybackStateMapper {
    public static final class Transition {
        private final int legacyState;
        private final boolean prepared;
        private final boolean firstFrame;
        private final boolean completed;
        private final boolean error;

        private Transition(int legacyState, boolean prepared, boolean firstFrame,
                           boolean completed, boolean error) {
            this.legacyState = legacyState;
            this.prepared = prepared;
            this.firstFrame = firstFrame;
            this.completed = completed;
            this.error = error;
        }

        public int legacyState() { return legacyState; }
        public boolean shouldDispatchPrepared() { return prepared; }
        public boolean shouldDispatchFirstFrame() { return firstFrame; }
        public boolean shouldDispatchCompleted() { return completed; }
        public boolean shouldDispatchError() { return error; }
    }

    private boolean preparedDispatched;
    private boolean firstFrameRendered;
    private boolean firstFrameDispatched;
    private boolean completedDispatched;
    private boolean errorDispatched;
    private boolean hasEnteredReady;

    /** Call before accepting events for each newly selected item. */
    public void resetForNewItem() {
        preparedDispatched = false;
        firstFrameRendered = false;
        firstFrameDispatched = false;
        completedDispatched = false;
        errorDispatched = false;
        hasEnteredReady = false;
    }

    /** Must be called only from the engine's actual rendered-first-frame callback. */
    public Transition onFirstFrame(@NonNull PlaybackSnapshot snapshot) {
        firstFrameRendered = true;
        return map(snapshot);
    }

    public Transition map(@NonNull PlaybackSnapshot snapshot) {
        boolean prepared = false;
        boolean firstFrame = false;
        boolean completed = false;
        boolean error = false;
        int legacyState;

        switch (snapshot.state()) {
            case IDLE:
            case RELEASED:
                legacyState = VideoView.STATE_IDLE;
                break;
            case BUFFERING:
                legacyState = VideoView.STATE_BUFFERING;
                break;
            case READY:
                if (!hasEnteredReady) {
                    hasEnteredReady = true;
                    if (!preparedDispatched) {
                        preparedDispatched = true;
                        prepared = true;
                    }
                }
                if (firstFrameRendered) {
                    legacyState = snapshot.isPlaying()
                            ? VideoView.STATE_PLAYING : VideoView.STATE_PAUSED;
                    if (!firstFrameDispatched) {
                        firstFrameDispatched = true;
                        firstFrame = true;
                    }
                } else {
                    legacyState = VideoView.STATE_PREPARED;
                }
                break;
            case ENDED:
                legacyState = VideoView.STATE_PLAYBACK_COMPLETED;
                if (!completedDispatched) {
                    completedDispatched = true;
                    completed = true;
                }
                break;
            case ERROR:
                legacyState = VideoView.STATE_ERROR;
                if (!errorDispatched) {
                    errorDispatched = true;
                    error = true;
                }
                break;
            default:
                legacyState = VideoView.STATE_IDLE;
                break;
        }
        return new Transition(legacyState, prepared, firstFrame, completed, error);
    }

    /** Shares the ERROR snapshot's one-shot gate with the engine error callback. */
    public Transition onError(@NonNull PlaybackSnapshot snapshot) {
        return map(new PlaybackSnapshot(PlaybackSnapshot.State.ERROR,
                snapshot.positionMs(), snapshot.bufferedPositionMs(),
                snapshot.durationMs(), false));
    }
}
