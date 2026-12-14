package com.qilin.tv.livekernel.fongmi;

import android.content.Context;

import com.qilin.tv.livekernel.api.LiveKernel;
import com.qilin.tv.livekernel.api.LiveKernelListener;
import com.qilin.tv.livekernel.api.LiveKernelSession;
import com.qilin.tv.livekernel.api.LivePlaybackRequest;

/**
 * Factory for isolated live sessions.
 *
 * <p>FongMi's engine/session ownership pattern is applied at the live boundary,
 * while the actual Media3 implementation and network data-source stack remain
 * Qilin-owned and version-compatible.</p>
 */
public final class FongMiLiveKernel implements LiveKernel {
    private final Context appContext;

    public FongMiLiveKernel(Context context) {
        if (context == null) throw new IllegalArgumentException("context must not be null");
        this.appContext = context.getApplicationContext();
    }

    /** Creates the lazy session shell used by the Doikki VideoView factory. */
    public FongMiLiveKernelSession createPlayer() {
        return new FongMiLiveKernelSession(appContext);
    }

    @Override
    public LiveKernelSession createSession(LivePlaybackRequest request, LiveKernelListener listener) {
        if (request == null) throw new IllegalArgumentException("request must not be null");
        return new FongMiLiveKernelSession(appContext, request, listener);
    }
}
