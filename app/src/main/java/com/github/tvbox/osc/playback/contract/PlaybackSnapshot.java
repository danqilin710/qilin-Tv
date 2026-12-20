package com.github.tvbox.osc.playback.contract;

/** Engine-neutral playback state snapshot. All time values are milliseconds. */
public final class PlaybackSnapshot {
    public enum State {
        IDLE,
        BUFFERING,
        READY,
        ENDED,
        ERROR,
        RELEASED
    }

    private final State state;
    private final long positionMs;
    private final long bufferedPositionMs;
    private final long durationMs;
    private final boolean playing;

    public PlaybackSnapshot(
            State state,
            long positionMs,
            long bufferedPositionMs,
            long durationMs,
            boolean playing) {
        this.state = state;
        this.positionMs = positionMs;
        this.bufferedPositionMs = bufferedPositionMs;
        this.durationMs = durationMs;
        this.playing = playing;
    }

    public State state() { return state; }
    public long positionMs() { return positionMs; }
    public long bufferedPositionMs() { return bufferedPositionMs; }
    public long durationMs() { return durationMs; }
    public boolean isPlaying() { return playing; }

    public static PlaybackSnapshot released() {
        return new PlaybackSnapshot(State.RELEASED, 0L, 0L, -1L, false);
    }
}
