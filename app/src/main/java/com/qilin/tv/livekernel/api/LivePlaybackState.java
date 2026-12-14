package com.qilin.tv.livekernel.api;

/** Stable state vocabulary exposed across the live-kernel boundary. */
public enum LivePlaybackState {
    IDLE,
    PREPARING,
    READY,
    PLAYING,
    BUFFERING,
    ENDED,
    ERROR,
    RELEASED
}
