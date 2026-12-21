package com.github.tvbox.osc.playback.contract;

import android.view.Surface;

/**
 * Host-facing playback contract. Implementations own their player, cache and
 * network resources. The host owns the supplied Surface and its lifecycle.
 *
 * All control methods are main-thread confined. release() is asynchronous;
 * PlaybackListener.onReleased() marks completion of owned-resource cleanup.
 */
public interface PlaybackEngine {
    void setListener(PlaybackListener listener);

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
}
