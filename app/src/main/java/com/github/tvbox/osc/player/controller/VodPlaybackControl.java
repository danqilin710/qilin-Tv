package com.github.tvbox.osc.player.controller;

/**
 * VOD controller-facing playback controls. The legacy implementation delegates
 * to Doikki; a future Debug implementation can delegate to the isolated engine.
 * Progress and fade methods are included to preserve existing controller timing.
 */
public interface VodPlaybackControl {
    void start();
    void pause();
    void togglePlay();
    boolean isPlaying();
    long getDuration();
    long getCurrentPosition();
    void seekTo(long positionMs);
    int getBufferedPercentage();
    void setSpeed(float speed);
    float getSpeed();
    long getTcpSpeed();
    int[] getVideoSize();
    void setScreenScaleType(int scaleType);
    void startProgress();
    void stopProgress();
    void startFadeOut();
    void stopFadeOut();

    /** Whether this control delegates business callbacks through the legacy Doikki listener. */
    default boolean dispatchesLegacyCallbacks() { return true; }
}
