package com.qilin.tv.livekernel.api;

import android.view.Surface;

/**
 * Owns exactly one live playback session and all resources created for it.
 * Implementations must make release() idempotent.
 */
public interface LiveKernelSession {
    String getSessionId();

    void setVideoSurface(Surface surface);

    void clearVideoSurface();

    void prepare();

    void play();

    void pause();

    void stop();

    void release();
}
