package com.qilin.tv.livekernel.api;

/**
 * Boundary for the independent live-playback engine.
 *
 * <p>This is an API contract only. P0 intentionally provides no implementation
 * and does not select or replace the legacy live player.</p>
 */
public interface LiveKernel {
    LiveKernelSession createSession(
            LivePlaybackRequest request,
            LiveKernelListener listener
    );
}
