package com.github.tvbox.osc.playback.contract;

/** Receives engine events on the Android main thread. */
public interface PlaybackListener {
    void onSnapshotChanged(PlaybackSnapshot snapshot);

    void onError(int errorCode, String errorCodeName, String safeMessage);

    /** Called after asynchronous engine and cache cleanup has completed. */
    void onReleased();
}
