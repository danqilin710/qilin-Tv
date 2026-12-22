package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import java.io.IOException;
import java.util.Objects;
import java9.util.concurrent.CompletionStage;

/** One worker-owned DataSource open/read/close cycle inside a playback operation. */
public final class VodPlaybackReadAttempt {
    private final VodPlaybackReadOperation owner;
    private final VodReadSession readSession;

    VodPlaybackReadAttempt(VodPlaybackReadOperation owner, VodReadSession readSession) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.readSession = Objects.requireNonNull(readSession, "readSession");
        readSession.cleanupCompletion().whenComplete((ignored, failure) ->
                owner.onAttemptCleanup(this, failure));
    }

    public VodRequest request() { return readSession.request(); }

    /** Must be called by the worker that will perform open/read and close. */
    public DataSource dataSource() { return readSession.dataSource(); }

    /** Signals only this attempt's active Call. */
    public void cancel() { readSession.cancel(); }

    public void recordFailure(Throwable failure) { readSession.recordFailure(failure); }

    /** Closes the DataSource on its owning worker. */
    public void closeFromWorker() throws IOException { readSession.closeFromWorker(); }

    public CompletionStage<Void> completion() { return readSession.completion(); }

    /** Cleanup can succeed even when the network read itself failed. */
    public CompletionStage<Void> cleanupCompletion() {
        return readSession.cleanupCompletion();
    }

    public boolean isCancelled() { return readSession.isCancelled(); }
}
