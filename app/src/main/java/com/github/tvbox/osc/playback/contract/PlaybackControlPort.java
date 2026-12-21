package com.github.tvbox.osc.playback.contract;

import android.view.Surface;

/**
 * Host-facing control boundary for playback UI.
 *
 * The UI talks only to this port; a build-specific implementation owns the
 * concrete PlaybackEngine. Methods are main-thread confined. The supplied
 * Surface remains owned by the host. release() completes asynchronously and
 * signals completion through Listener.onReleased().
 */
public interface PlaybackControlPort {
    void setListener(Listener listener);

    void prepare(PlaybackRequest request);

    void play();

    void pause();

    void seekTo(long positionMs);

    void setPlaybackSpeed(float speed);

    float playbackSpeed();

    void stop();

    void attachSurface(Surface surface);

    void clearSurface();

    PlaybackSnapshot snapshot();

    void release();

    interface Listener {
        void onSnapshotChanged(PlaybackSnapshot snapshot);

        void onFirstFrameRendered();

        void onError(int errorCode, String errorCodeName, String safeMessage);

        void onReleased();
    }
}
