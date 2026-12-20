package com.github.tvbox.osc.playback.contract;

/** Receives engine events on the Android main thread. */
public interface PlaybackListener {
    void onSnapshotChanged(PlaybackSnapshot snapshot);

    /** Actual renderer first-frame notification; not inferred from READY/isPlaying. */
    void onFirstFrameRendered();

    void onError(int errorCode, String errorCodeName, String safeMessage);

    /** Called after asynchronous engine and cache cleanup has completed. */
    void onReleased();
}
