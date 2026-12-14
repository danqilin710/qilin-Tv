package com.qilin.tv.livekernel.api;

/** Receives state and failure events for one session only. */
public interface LiveKernelListener {
    void onStateChanged(String sessionId, LivePlaybackState state);

    void onError(String sessionId, int errorCode, String message, Throwable cause);
}
