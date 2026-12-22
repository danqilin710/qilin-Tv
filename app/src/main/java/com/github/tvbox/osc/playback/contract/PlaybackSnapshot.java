package com.github.tvbox.osc.playback.contract;

public final class PlaybackSnapshot {
    public enum State { IDLE, BUFFERING, READY, ENDED, ERROR, RELEASED }

    private final State state;
    private final long positionMs;
    private final long bufferedPositionMs;
    private final long durationMs;
    private final boolean playing;
    private final boolean playWhenReady;
    private final float playbackSpeed;
    private final int videoWidth;
    private final int videoHeight;

    public PlaybackSnapshot(State state, long positionMs, long bufferedPositionMs,
                            long durationMs, boolean playing) {
        this(state, positionMs, bufferedPositionMs, durationMs, playing, playing, 1.0f, 0, 0);
    }

    public PlaybackSnapshot(State state, long positionMs, long bufferedPositionMs,
                            long durationMs, boolean playing, float playbackSpeed,
                            int videoWidth, int videoHeight) {
        this(state, positionMs, bufferedPositionMs, durationMs, playing, playing,
                playbackSpeed, videoWidth, videoHeight);
    }

    public PlaybackSnapshot(State state, long positionMs, long bufferedPositionMs,
                            long durationMs, boolean playing, boolean playWhenReady,
                            float playbackSpeed, int videoWidth, int videoHeight) {
        this.state = state;
        this.positionMs = positionMs;
        this.bufferedPositionMs = bufferedPositionMs;
        this.durationMs = durationMs;
        this.playing = playing;
        this.playWhenReady = playWhenReady;
        this.playbackSpeed = playbackSpeed > 0.0f ? playbackSpeed : 1.0f;
        this.videoWidth = Math.max(0, videoWidth);
        this.videoHeight = Math.max(0, videoHeight);
    }

    public State state() { return state; }
    public long positionMs() { return positionMs; }
    public long bufferedPositionMs() { return bufferedPositionMs; }
    public long durationMs() { return durationMs; }
    public boolean isPlaying() { return playing; }
    /** True when playback is intended to continue, including while buffering. */
    public boolean isPlayWhenReady() { return playWhenReady; }
    public float playbackSpeed() { return playbackSpeed; }
    public int videoWidth() { return videoWidth; }
    public int videoHeight() { return videoHeight; }

    public static PlaybackSnapshot released() {
        return new PlaybackSnapshot(State.RELEASED, 0L, 0L, -1L, false);
    }
}
