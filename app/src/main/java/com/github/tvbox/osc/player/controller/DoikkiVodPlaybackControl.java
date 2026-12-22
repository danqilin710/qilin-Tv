package com.github.tvbox.osc.player.controller;

import androidx.annotation.NonNull;
import xyz.doikki.videoplayer.controller.ControlWrapper;

/** Compatibility adapter preserving the existing Doikki control behavior. */
final class DoikkiVodPlaybackControl implements VodPlaybackControl {
    private final ControlWrapper delegate;

    DoikkiVodPlaybackControl(@NonNull ControlWrapper delegate) {
        this.delegate = delegate;
    }

    @Override public void start() { delegate.start(); }
    @Override public void pause() { delegate.pause(); }
    @Override public void togglePlay() { delegate.togglePlay(); }
    @Override public boolean isPlaying() { return delegate.isPlaying(); }
    @Override public long getDuration() { return delegate.getDuration(); }
    @Override public long getCurrentPosition() { return delegate.getCurrentPosition(); }
    @Override public void seekTo(long positionMs) { delegate.seekTo(positionMs); }
    @Override public int getBufferedPercentage() { return delegate.getBufferedPercentage(); }
    @Override public void setSpeed(float speed) { delegate.setSpeed(speed); }
    @Override public float getSpeed() { return delegate.getSpeed(); }
    @Override public long getTcpSpeed() { return delegate.getTcpSpeed(); }
    @Override public int[] getVideoSize() { return delegate.getVideoSize(); }
    @Override public void setScreenScaleType(int scaleType) { delegate.setScreenScaleType(scaleType); }
    @Override public void startProgress() { delegate.startProgress(); }
    @Override public void stopProgress() { delegate.stopProgress(); }
    @Override public void startFadeOut() { delegate.startFadeOut(); }
    @Override public void stopFadeOut() { delegate.stopFadeOut(); }
}
